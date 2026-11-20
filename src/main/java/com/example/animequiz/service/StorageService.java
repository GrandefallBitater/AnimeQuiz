package com.example.animequiz.service;

import com.example.animequiz.exceptions.InvalidInputException;
import com.google.common.util.concurrent.Striped;
import jakarta.annotation.PostConstruct;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.*;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.Lock;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

@Service
public class StorageService {

    private static final long MAX_AVATAR_BYTES = 5L * 1024 * 1024;

    private static final int LOCK_STRIPES = 64;

    private final Path root;
    private final Path avatarsDir;

    private final Striped<Lock> locks = Striped.lock(LOCK_STRIPES);
    private final Map<String, String> avatarsIndex = new ConcurrentHashMap<>();

    public StorageService(@Value("${app.storage.location}") String location) {
        this.root = Paths.get(location).toAbsolutePath().normalize();
        this.avatarsDir = root.resolve("avatars");
    }

    @PostConstruct
    public void init() {
        try {
            Files.createDirectories(avatarsDir);
            File[] files = avatarsDir.toFile().listFiles();
            if (files != null) {
                for (File file : files) {
                    if (file.isDirectory()) {
                        continue;
                    }
                    String fileName = file.getName();
                    int dotIndex = fileName.lastIndexOf('.');

                    if (dotIndex > 0) {
                        String name = fileName.substring(0, dotIndex);
                        String extension = fileName.substring(dotIndex + 1);
                        avatarsIndex.put(name, extension);
                    }
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Не удалось подготовить хранилище: " + root, e);
        }
    }

    private Lock lockFor(String key) {
        return locks.get(key);
    }

    public static String sanitizeKey(String key) {
        if (key == null) throw new IllegalArgumentException("Пустой ключ хранилища");
        String cleaned = key.replaceAll("[^A-Za-z0-9_-]", "_");
        if (cleaned.isBlank()) throw new IllegalArgumentException("Пустой ключ хранилища");
        return cleaned;
    }

    public void saveAvatar(String key, MultipartFile file) throws IOException {
        if (file == null || file.isEmpty()) {
            throw new InvalidInputException("Файл не выбран");
        }
        if (file.getSize() > MAX_AVATAR_BYTES) {
            throw new InvalidInputException("Файл слишком большой (макс. 5 МБ)");
        }
        byte[] bytes = file.getBytes();
        String mime = MimeTypes.detectMime(bytes);

        if (!MimeTypes.isAllowedMime(mime)) {
            throw new InvalidInputException("Недопустимый формат: разрешены PNG, JPEG, GIF, WEBP");
        }

        String ext = MimeTypes.extFor(mime);

        String safe = sanitizeKey(key);
        Lock lock = lockFor("avatar:" + safe);
        lock.lock();
        try {
            deleteAvatar(safe);
            Path target = avatarsDir.resolve(safe + "." + ext);
            file.transferTo(target);
            avatarsIndex.put(safe, ext);
        } finally {
            lock.unlock();
        }
    }

    public Optional<Path> findAvatar(String key) {
        String safe = sanitizeKey(key);
        String ext = avatarsIndex.get(safe);
        if (ext == null) {
            return Optional.empty();
        }

        Path file = avatarsDir.resolve(safe + "." + ext);
        if (Files.isRegularFile(file)) {
            return Optional.of(file);
        }

        avatarsIndex.remove(safe, ext);
        return Optional.empty();
    }

    public void deleteAvatar(String key) throws IOException {
        String safe = sanitizeKey(key);
        Path path = findAvatar(safe).orElse(null);
        if (path == null) {
            avatarsIndex.remove(safe);
            return;
        }
        try {
            Files.deleteIfExists(path);
            avatarsIndex.remove(safe);
        } catch (IOException e) {
            throw new IOException("Не удалось удалить аватар:" + safe, e);
        }
    }

    public static MediaType mediaTypeFor(Path p) {
        String name = p.getFileName().toString().toLowerCase();
        if (name.endsWith(".png")) return MediaType.IMAGE_PNG;
        if (name.endsWith(".gif")) return MediaType.IMAGE_GIF;
        if (name.endsWith(".webp")) return MediaType.parseMediaType("image/webp");
        return MediaType.IMAGE_JPEG;
    }
}
