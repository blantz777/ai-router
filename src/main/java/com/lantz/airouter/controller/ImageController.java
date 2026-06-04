package com.lantz.airouter.controller;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Serves generated images stored under /tmp/ai-router-images/.
 *
 * Images are created by ClusterTools.generateImage() and McpController.generateImage()
 * and saved as PNG files with UUID-based filenames.  This endpoint makes them
 * accessible to any client on the LAN by URL rather than requiring direct
 * filesystem access to the router machine.
 *
 * Example: GET http://10.0.1.251:8080/images/generated_abc123.png
 */
@RestController
public class ImageController {

    private static final Logger log = LoggerFactory.getLogger(ImageController.class);
    private static final Path IMAGE_DIR = Path.of("/tmp/ai-router-images");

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
}
