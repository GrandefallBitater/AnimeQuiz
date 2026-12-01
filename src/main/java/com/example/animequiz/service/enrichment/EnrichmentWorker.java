package com.example.animequiz.service.enrichment;

import com.example.animequiz.entity.Anime;
import com.example.animequiz.exceptions.NotFoundException;
import com.example.animequiz.repository.AnimeRepository;
import com.example.animequiz.repository.ImportJobRepository;
import com.example.animequiz.service.PosterStorageService;
import com.example.animequiz.service.catalog.AnimeCatalogService;
import com.example.animequiz.service.importer.MalService;
import com.example.animequiz.service.importer.ShikimoriService;
import com.example.animequiz.service.importer.YummyAnimeService;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Async;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * Обогащение в три фазы: короткое чтение состояния, сетевые вызовы вне транзакции, короткая запись.
 * Так соединение из пула не занято на время внешних запросов и ожидания rate limiter'а.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class EnrichmentWorker {

    private static final int BATCH_SIZE = 40;

    private final AnimeRepository animeRepository;
    private final EnrichmentTxService tx;
    private final PosterStorageService posterStorage;
    private final ShikimoriService shikimori;
    private final MalService mal;
    private final YummyAnimeService yummy;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final ObjectProvider<EnrichmentWorker> self;
    private final ImportJobRepository jobRepo;
    private final AtomicBoolean triggerRequested = new AtomicBoolean(false);

    public void trigger() {
        triggerRequested.set(true);
    }

    @Scheduled(fixedRateString = "PT15S")
    public void tick() {
        if (jobRepo.findFirstByTypeAndStateOrderByIdDesc("site_import", "running")
                .isPresent()) {
            return;
        }
        try {
            self.getObject().processTick();
        } catch (Exception e) {
            log.warn("Enrichment tick не поставлен в очередь, повтор на следующем тике: {}", e.toString());
        }
    }

    @Async
    public void processTick() {
        boolean triggered = triggerRequested.getAndSet(false);
        if (!triggered && !running.compareAndSet(false, true)) return;
        if (triggered && !running.compareAndSet(false, true)) {
            triggerRequested.set(true);
            return;
        }
        try {
            processBatch();
        } finally {
            running.set(false);
        }
    }

    private void processBatch() {
        List<Anime> queue = animeRepository.findEnrichQueue(Instant.now(), PageRequest.of(0, BATCH_SIZE));
        if (queue.isEmpty()) return;

        log.info("EnrichmentWorker: обрабатываю {} тайтлов", queue.size());
        for (Anime a : queue) {
            try {
                enrichOne(a.getId());
            } catch (Exception e) {
                log.warn("Enrich fail animeId={}: {}", a.getId(), e.toString());
                tx.markFailed(a.getId(), e.getMessage());
            }
        }
    }

    public void enrichOne(Long animeId) {
        EnrichmentTxService.Target target = tx.loadTarget(animeId);
        if (target == null) return;

        Set<String> sources = new HashSet<>(target.sources());
        AnimeCatalogService.AnimePatch patch = null;

        if (target.shikimoriId() != null && !sources.contains("shikimori")) {
            try {
                patch = shikimori.fetchFull(target.shikimoriId());
                sources.add("shikimori");
            } catch (NotFoundException e) {
                log.info("Shikimori 404 animeId={} shikiId={} — пропускаю", animeId, target.shikimoriId());
                sources.add("shikimori");
            } catch (Exception e) {
                log.warn("Shikimori fail animeId={} shikiId={}: {}", animeId, target.shikimoriId(), e.toString());
                tx.markFailed(animeId, "shikimori: " + e.getMessage());
                return;
            }
        }

        if (!sources.contains("yummy")) {
            try {
                AnimeCatalogService.AnimePatch y = null;

                if (target.yummyId() != null) {
                    try {
                        y = yummy.fetchFull(target.yummyId());
                    } catch (NotFoundException e) {
                        log.info("Yummy 404 animeId={} yummyId={}", animeId, target.yummyId());
                    } catch (Exception e) {
                        log.warn(
                                "Yummy fetchFull fail animeId={} yummyId={}: {}",
                                animeId,
                                target.yummyId(),
                                e.toString());
                    }
                }

                if (y == null && target.shikimoriId() != null) {
                    List<AnimeCatalogService.AnimePatch> list =
                            yummy.fetchByShikimoriIds(List.of(target.shikimoriId()));
                    if (!list.isEmpty()) y = list.get(0);
                }
                if (y == null && target.malId() != null) {
                    List<AnimeCatalogService.AnimePatch> list = yummy.fetchByMalIds(List.of(target.malId()));
                    if (!list.isEmpty()) y = list.get(0);
                }

                if (y != null) {
                    patch = mergePatches(patch, y);
                }
                sources.add("yummy");
            } catch (Exception e) {
                log.debug("Yummy не дал данных для {}: {}", animeId, e.toString());
            }
        }

        if (target.posterUrl() == null && !sources.contains("mal") && target.malId() != null) {
            try {
                patch = mergePatches(patch, mal.fetchFull(target.malId()));
                sources.add("mal");
            } catch (Exception e) {
                log.debug("MAL не дал данных для {}: {}", target.malId(), e.toString());
                sources.add("mal");
            }
        }

        String posterUrl = firstNonBlank(patch == null ? null : patch.posterUrl(), target.posterUrl());
        PosterStorageService.StoredPoster poster = null;
        boolean posterFailed = false;
        if (!target.posterStored() && posterUrl != null && !posterUrl.isBlank()) {
            try {
                poster = posterStorage.downloadAndStore(posterUrl);
            } catch (Exception e) {
                log.warn("Постер fail animeId={} url={}: {}", animeId, posterUrl, e.toString());
                posterFailed = true;
            }
        }

        tx.applyResult(target, patch, sources, poster, posterFailed);
    }

    private static AnimeCatalogService.AnimePatch mergePatches(
            AnimeCatalogService.AnimePatch a, AnimeCatalogService.AnimePatch b) {
        if (a == null) return b;
        if (b == null) return a;
        return AnimeCatalogService.AnimePatch.builder()
                .shikimoriId(firstNonNull(a.shikimoriId(), b.shikimoriId()))
                .malId(firstNonNull(a.malId(), b.malId()))
                .yummyId(firstNonNull(a.yummyId(), b.yummyId()))
                .name(firstNonBlank(a.name(), b.name()))
                .russian(firstNonBlank(a.russian(), b.russian()))
                .title(firstNonBlank(a.title(), b.title()))
                .kind(firstNonBlank(a.kind(), b.kind()))
                .airingStatus(firstNonBlank(a.airingStatus(), b.airingStatus()))
                .totalEpisodes(a.totalEpisodes() != null ? a.totalEpisodes() : b.totalEpisodes())
                .url(firstNonBlank(a.url(), b.url()))
                .posterUrl(firstNonBlank(a.posterUrl(), b.posterUrl()))
                .completeness(rank(a.completeness()) >= rank(b.completeness()) ? a.completeness() : b.completeness())
                .build();
    }

    private static <T> T firstNonNull(T a, T b) {
        return a != null ? a : b;
    }

    private static String firstNonBlank(String a, String b) {
        return (a != null && !a.isBlank()) ? a : b;
    }

    private static int rank(String c) {
        return switch (c == null ? "stub" : c) {
            case "full" -> 3;
            case "partial" -> 2;
            default -> 1;
        };
    }
}
