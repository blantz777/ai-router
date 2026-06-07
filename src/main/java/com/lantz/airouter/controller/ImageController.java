package com.lantz.airouter.controller;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Serves generated images stored under /tmp/ai-router-images/ and automatically
 * evicts files older than {@code image.eviction-minutes} (default 60 minutes).
 *
 * Images are created by ClusterTools.generateImage() and McpController.generateImage()
 * and saved as PNG files with UUID-based filenames.  This endpoint makes them
 * accessible to any client on the LAN by URL rather than requiring direct
 * filesystem access to the router machine.
 *
 * Eviction runs every 10 minutes on a daemon thread — the same cadence as
 * SessionMemoryStore — keeping /tmp/ai-router-images/ from growing unboundedly.
 *
 * Example: GET http://10.0.1.251:8080/images/generated_abc123.png
 */
@RestController
public class ImageController {

    private static final Logger log = LoggerFactory.getLogger(ImageController.class);
    private static final Path IMAGE_DIR = Path.of("/tmp/ai-router-images");

    private final long evictionMinutes;

    /**
     * Creates an {@code ImageController} and schedules the eviction background task.
     *
     * @param evictionMinutes number of minutes after which generated images are deleted
     *                        (default: 60, configurable via {@code image.eviction-minutes})
     */
    public ImageController(
            @Value("${image.eviction-minutes:60}") long evictionMinutes) {
        this.evictionMinutes = evictionMinutes;

        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "image-eviction");
            t.setDaemon(true);
            return t;
        });
        scheduler.scheduleAtFixedRate(this::evictOldImages, 10, 10, TimeUnit.MINUTES);
    }

    /**
     * Serves a generated image by filename.
     *
     * @param filename the image filename (path traversal attempts are rejected with 400)
     * @return the PNG image bytes, or a 404/400 response if the file is missing or invalid
     * @throws IOException if reading the image file fails
     */
    @GetMapping("/images/{filename}")
    public ResponseEntity<byte[]> serveImage(@PathVariable String filename) throws IOException {
        // Basic path traversal guard — reject anything with separators or parent refs
        if (filename.contains("/") || filename.contains("\\") || filename.contains("..")) {
            log.warn("Rejected path traversal attempt: {}", filename);
            return ResponseEntity.badRequest().build();
        }

        Path imagePath = IMAGE_DIR.resolve(filename);
        log.info("Image request: {} → {} exists={}", filename, imagePath, Files.exists(imagePath));

        if (!Files.exists(imagePath) || !Files.isRegularFile(imagePath)) {
            // List what IS in the directory to help diagnose mismatches
            if (Files.isDirectory(IMAGE_DIR)) {
                try (var s = Files.list(IMAGE_DIR)) {
                    log.info("Available images: {}", s.map(Path::getFileName).toList());
                }
            } else {
                log.info("Image directory does not exist: {}", IMAGE_DIR);
            }
            return ResponseEntity.notFound().build();
        }

        return ResponseEntity.ok()
                .contentType(MediaType.IMAGE_PNG)
                .body(Files.readAllBytes(imagePath));
    }

    // ── Eviction ──────────────────────────────────────────────────────────────

    private void evictOldImages() {
        if (!Files.isDirectory(IMAGE_DIR)) return;

        Instant cutoff = Instant.now().minusSeconds(evictionMinutes * 60);
        AtomicInteger deleted = new AtomicInteger();

        try (var stream = Files.list(IMAGE_DIR)) {
            stream.filter(Files::isRegularFile).forEach(file -> {
                try {
                    BasicFileAttributes attrs = Files.readAttributes(file, BasicFileAttributes.class);
                    if (attrs.lastModifiedTime().toInstant().isBefore(cutoff)) {
                        Files.delete(file);
                        deleted.incrementAndGet();
                        log.debug("Evicted image: {}", file.getFileName());
                    }
                } catch (IOException e) {
                    log.warn("Could not evict image {}: {}", file.getFileName(), e.getMessage());
                }
            });
        } catch (IOException e) {
            log.warn("Image eviction scan failed: {}", e.getMessage());
        }

        if (deleted.get() > 0) {
            log.info("Image eviction: deleted {} file(s) older than {} minutes",
                    deleted.get(), evictionMinutes);
        }
    }
}
