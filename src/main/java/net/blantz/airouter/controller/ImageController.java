/*
 * Copyright (C) 2026 Brian Lantz
 *
 * This program is free software: you can redistribute it and/or modify it under
 * the terms of the GNU General Public License as published by the Free Software
 * Foundation, either version 3 of the License, or (at your option) any later
 * version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY
 * WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A
 * PARTICULAR PURPOSE. See the GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License along with
 * this program. If not, see <https://www.gnu.org/licenses/>.
 */
package net.blantz.airouter.controller;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/**
 * Serves generated images stored under {@code image.dir} ({@code ~/ai-env/router/images}) and
 * automatically evicts files older than {@code image.eviction-days} (default 14 days).
 *
 * <p>Images are created by {@code GenerateImageTool} and saved as PNG files with UUID-based
 * filenames. This endpoint makes them accessible to any client on the LAN by URL rather than
 * requiring direct filesystem access to the router machine.
 *
 * <p>Retention is measured in days, not minutes — an image referenced by a conversation's {@code
 * edit_image_url} (see {@code GenerateImageTool}) needs to survive long enough to still be usable
 * as an edit source days or weeks later, not just within the same session. Eviction runs once a day
 * on a daemon thread, keeping the folder from growing unboundedly without needing finer-grained
 * scheduling for a retention window this long.
 *
 * <p>Example: GET http://&lt;router-host&gt;:8080/images/generated_abc123.png
 */
@RestController
public class ImageController {

  private static final Logger log = LoggerFactory.getLogger(ImageController.class);

  private final Path imageDir;
  private final long evictionDays;

  /**
   * Creates an {@code ImageController} and schedules the eviction background task.
   *
   * @param evictionDays number of days after which generated images are deleted (default: 14,
   *     configurable via {@code image.eviction-days})
   * @param imageDir directory the generated images are served from and evicted in (default {@code
   *     ai-router-images} in the user's temporary folder; application.properties sets {@code
   *     image.dir})
   */
  public ImageController(
      @Value("${image.eviction-days:14}") final long evictionDays,
      @Value("${image.dir:${java.io.tmpdir}/ai-router-images}") final String imageDir) {
    this.evictionDays = evictionDays;
    this.imageDir = Path.of(imageDir);

    final ScheduledExecutorService scheduler =
        Executors.newSingleThreadScheduledExecutor(
            r -> {
              final Thread thread = new Thread(r, "image-eviction");
              thread.setDaemon(true);
              return thread;
            });
    // Fire-and-forget: runs until the daemon scheduler stops.
    final ScheduledFuture<?> unused =
        scheduler.scheduleAtFixedRate(this::evictOldImages, 1, 1, TimeUnit.DAYS);
  }

  /**
   * Serves a generated image by filename.
   *
   * @param filename the image filename (path traversal attempts are rejected with 400)
   * @return the PNG image bytes, or a 404/400 response if the file is missing or invalid
   * @throws IOException if reading the image file fails
   */
  @GetMapping("/images/{filename}")
  public ResponseEntity<byte[]> serveImage(@PathVariable final String filename) throws IOException {
    final ResponseEntity<byte[]> response;
    // Basic path traversal guard — reject anything with separators or parent refs
    if (filename.contains("/") || filename.contains("\\") || filename.contains("..")) {
      log.warn("Rejected path traversal attempt: {}", filename);
      response = ResponseEntity.badRequest().build();
    } else {
      final Path imagePath = imageDir.resolve(filename);
      log.info("Image request: {} → {} exists={}", filename, imagePath, Files.exists(imagePath));

      if (!Files.exists(imagePath) || !Files.isRegularFile(imagePath)) {
        // List what IS in the directory to help diagnose mismatches
        if (Files.isDirectory(imageDir)) {
          try (Stream<Path> dirStream = Files.list(imageDir)) {
            log.info("Available images: {}", dirStream.map(Path::getFileName).toList());
          }
        } else {
          log.info("Image directory does not exist: {}", imageDir);
        }
        response = ResponseEntity.notFound().build();
      } else {
        response =
            ResponseEntity.ok()
                .contentType(MediaType.IMAGE_PNG)
                .body(Files.readAllBytes(imagePath));
      }
    }
    return response;
  }

  // ── Eviction ──────────────────────────────────────────────────────────────

  private void evictOldImages() {
    if (!Files.isDirectory(imageDir)) return;

    final Instant cutoff = Instant.now().minus(Duration.ofDays(evictionDays));
    final AtomicInteger deleted = new AtomicInteger();

    try (Stream<Path> stream = Files.list(imageDir)) {
      stream
          .filter(Files::isRegularFile)
          .forEach(
              file -> {
                try {
                  final BasicFileAttributes attrs =
                      Files.readAttributes(file, BasicFileAttributes.class);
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
      log.info(
          "Image eviction: deleted {} file(s) older than {} days", deleted.get(), evictionDays);
    }
  }
}
