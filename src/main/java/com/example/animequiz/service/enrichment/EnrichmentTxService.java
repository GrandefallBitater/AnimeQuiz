package com.example.animequiz.service.enrichment;

import com.example.animequiz.entity.Anime;
import com.example.animequiz.repository.AnimeRepository;
import com.example.animequiz.service.PosterStorageService;
import com.example.animequiz.service.catalog.AnimeCatalogService;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Транзакционная часть обогащения: только чтение состояния и запись результата.
 *
 * <p>Никаких обращений к внешним сервисам и файловой системе — иначе соединение из пула будет
 * занято на всё время сетевого вызова.
 */
@Service
@RequiredArgsConstructor
public class EnrichmentTxService {

    private final AnimeRepository animeRepository;
    private final AnimeCatalogService catalog;

    /** Снимок состояния тайтла, нужный для сетевой фазы. Живёт вне транзакции. */
    public record Target(
            Long id,
            Long shikimoriId,
            Long yummyId,
            Long malId,
            String posterUrl,
            boolean posterStored,
            Set<String> sources) {}

    @Transactional(readOnly = true)
    public Target loadTarget(Long animeId) {
        return animeRepository
                .findById(animeId)
                .map(a -> new Target(
                        a.getId(),
                        a.getShikimoriId(),
                        a.getYummyId(),
                        a.getMalId(),
                        a.getPosterUrl(),
                        a.getPosterHash() != null,
                        a.getEnrichedSources() == null
                                ? Set.of()
                                : Set.copyOf(Arrays.asList(a.getEnrichedSources()))))
                .orElse(null);
    }

    @Transactional
    public void applyResult(
            Target target,
            AnimeCatalogService.AnimePatch patch,
            Set<String> sources,
            PosterStorageService.StoredPoster poster,
            boolean posterFailed) {
        if (patch != null) {
            catalog.upsert(patch);
        }

        Anime a = animeRepository.findById(target.id()).orElse(null);
        if (a == null) return;

        if (poster != null) {
            if (a.getPosterHash() == null) {
                a.setPosterHash(poster.hash());
                a.setPosterExt(poster.ext());
                a.setPosterMime(poster.mime());
                a.setPosterStatus("ready");
            }
        } else if (a.getPosterUrl() == null || a.getPosterUrl().isBlank()) {
            a.setPosterStatus("no_image");
        } else if (posterFailed) {
            a.setPosterStatus("failed");
        }

        a.setEnrichedSources(sources.toArray(String[]::new));
        a.setEnrichedAt(Instant.now());
        a.setEnrichAttempts(a.getEnrichAttempts() + 1);
        a.setEnrichNextAt(null);

        if ("stub".equals(a.getCompleteness()) && patch != null) {
            a.setCompleteness("partial");
        }

        animeRepository.save(a);
    }

    @Transactional
    public void markFailed(Long animeId, String error) {
        animeRepository.findById(animeId).ifPresent(a -> {
            int attempts = a.getEnrichAttempts() + 1;
            a.setEnrichAttempts(attempts);
            a.setEnrichLastError(error);
            a.setEnrichNextAt(Instant.now().plus(backoff(attempts)));
            animeRepository.save(a);
        });
    }

    private static Duration backoff(int attempts) {
        long minutes = switch (attempts) {
            case 1 -> 5;
            case 2 -> 30;
            case 3 -> 120;
            case 4 -> 720;
            default -> 1440;
        };
        return Duration.ofMinutes(minutes);
    }
}
