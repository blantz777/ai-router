package com.lantz.airouter.controller;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("ImageController")
class ImageControllerTest {

    private static final Path IMAGE_DIR = Path.of("/tmp/ai-router-images");

    private ImageController controller;
    private final List<Path> createdFiles = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        Files.createDirectories(IMAGE_DIR);
        controller = new ImageController(60);
    }

    @AfterEach
    void cleanUp() throws Exception {
        for (Path f : createdFiles) {
            Files.deleteIfExists(f);
        }
        createdFiles.clear();
    }

    private Path createTestFile(String name, byte[] content) throws Exception {
        Path p = IMAGE_DIR.resolve(name);
        Files.write(p, content);
        createdFiles.add(p);
        return p;
    }

    @Nested
    @DisplayName("serveImage")
    class ServeImage {

        @Test
        @DisplayName("returns PNG bytes when file exists")
        void returnsFile() throws Exception {
            String filename = "test_" + UUID.randomUUID() + ".png";
            byte[] pngBytes = {(byte) 0x89, 0x50, 0x4E, 0x47};
            createTestFile(filename, pngBytes);

            ResponseEntity<byte[]> result = controller.serveImage(filename);

            assertEquals(HttpStatus.OK, result.getStatusCode());
            assertArrayEquals(pngBytes, result.getBody());
        }

        @Test
        @DisplayName("returns 404 when file does not exist")
        void returns404WhenMissing() throws Exception {
            ResponseEntity<byte[]> result = controller.serveImage("nonexistent_xyz_" + UUID.randomUUID() + ".png");
            assertEquals(HttpStatus.NOT_FOUND, result.getStatusCode());
        }

        @Test
        @DisplayName("returns 400 for path traversal with ..")
        void rejects400ForDotDot() throws Exception {
            ResponseEntity<byte[]> result = controller.serveImage("../secret.txt");
            assertEquals(HttpStatus.BAD_REQUEST, result.getStatusCode());
        }

        @Test
        @DisplayName("returns 400 for path traversal with /")
        void rejects400ForSlash() throws Exception {
            ResponseEntity<byte[]> result = controller.serveImage("subdir/file.png");
            assertEquals(HttpStatus.BAD_REQUEST, result.getStatusCode());
        }

        @Test
        @DisplayName("returns 400 for path traversal with backslash")
        void rejects400ForBackslash() throws Exception {
            ResponseEntity<byte[]> result = controller.serveImage("sub\\file.png");
            assertEquals(HttpStatus.BAD_REQUEST, result.getStatusCode());
        }

        @Test
        @DisplayName("returns 404 and logs 'directory does not exist' when IMAGE_DIR is absent")
        void returns404WhenDirMissing() throws Exception {
            // Delete all files in IMAGE_DIR, then delete the directory to cover the else-branch (L74)
            if (Files.exists(IMAGE_DIR)) {
                try (var s = Files.list(IMAGE_DIR)) {
                    s.forEach(f -> {
                        try { Files.deleteIfExists(f); } catch (Exception ignored) {}
                    });
                }
                Files.deleteIfExists(IMAGE_DIR);
            }
            try {
                ResponseEntity<byte[]> result = controller.serveImage("ghost.png");
                assertEquals(HttpStatus.NOT_FOUND, result.getStatusCode());
            } finally {
                Files.createDirectories(IMAGE_DIR); // restore for subsequent tests
            }
        }

        @Test
        @DisplayName("evictOldImages returns early when IMAGE_DIR does not exist")
        void evictEarlyWhenDirMissing() throws Exception {
            // Delete IMAGE_DIR, then invoke evictOldImages — should return at the isDirectory guard
            if (Files.exists(IMAGE_DIR)) {
                try (var s = Files.list(IMAGE_DIR)) {
                    s.forEach(f -> {
                        try { Files.deleteIfExists(f); } catch (Exception ignored) {}
                    });
                }
                Files.deleteIfExists(IMAGE_DIR);
            }
            try {
                java.lang.reflect.Method m = ImageController.class.getDeclaredMethod("evictOldImages");
                m.setAccessible(true);
                assertDoesNotThrow(() -> {
                    try { m.invoke(controller); } catch (Exception e) { throw new RuntimeException(e); }
                });
            } finally {
                Files.createDirectories(IMAGE_DIR);
            }
        }
    }

    @Nested
    @DisplayName("evictOldImages")
    class EvictOldImages {

        @Test
        @DisplayName("deletes files older than eviction threshold")
        void deletesOldFiles() throws Exception {
            String filename = "evict_old_" + UUID.randomUUID() + ".png";
            Path oldFile = createTestFile(filename, new byte[]{0x01});
            // Set last-modified time to 2 hours ago
            java.nio.file.attribute.FileTime oldTime = java.nio.file.attribute.FileTime.from(
                    java.time.Instant.now().minusSeconds(7200));
            Files.setLastModifiedTime(oldFile, oldTime);

            ImageController shortEviction = new ImageController(1); // 1-minute eviction
            Method m = ImageController.class.getDeclaredMethod("evictOldImages");
            m.setAccessible(true);
            m.invoke(shortEviction);

            assertFalse(Files.exists(oldFile), "Old file should have been evicted");
            createdFiles.remove(oldFile); // already deleted
        }

        @Test
        @DisplayName("keeps files newer than eviction threshold")
        void keepsNewFiles() throws Exception {
            String filename = "keep_new_" + UUID.randomUUID() + ".png";
            Path newFile = createTestFile(filename, new byte[]{0x02});

            Method m = ImageController.class.getDeclaredMethod("evictOldImages");
            m.setAccessible(true);
            m.invoke(controller);

            assertTrue(Files.exists(newFile), "New file should not be deleted");
        }
    }
}
