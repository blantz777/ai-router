package com.lantz.airouter.controller;

import static org.junit.jupiter.api.Assertions.*;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

@DisplayName("ImageController")
class ImageControllerTest {

  /**
   * Per-test isolated image directory. JUnit creates a fresh directory for every test method and
   * deletes it afterwards (even on failure), so no test can leak global filesystem state — this is
   * what eliminates the historic flake caused by sharing {@code /tmp/ai-router-images}.
   */
  @TempDir Path imageDir;

  private ImageController controller;

  @BeforeEach
  void setUp() {
    controller = new ImageController(60, imageDir.toString());
  }

  private Path createTestFile(final String name, final byte[] content) throws Exception {
    final Path p = imageDir.resolve(name);
    Files.write(p, content);
    return p;
  }

  @Nested
  @DisplayName("serveImage")
  class ServeImage {

    @Test
    @DisplayName("returns PNG bytes when file exists")
    void returnsFile() throws Exception {
      final String filename = "test_" + UUID.randomUUID() + ".png";
      final byte[] pngBytes = {(byte) 0x89, 0x50, 0x4E, 0x47};
      createTestFile(filename, pngBytes);

      final ResponseEntity<byte[]> result = controller.serveImage(filename);

      assertAll(
          () -> assertEquals(HttpStatus.OK, result.getStatusCode()),
          () -> assertArrayEquals(pngBytes, result.getBody()));
    }

    @Test
    @DisplayName("returns 404 when file does not exist")
    void returns404WhenMissing() throws Exception {
      final ResponseEntity<byte[]> result =
          controller.serveImage("nonexistent_xyz_" + UUID.randomUUID() + ".png");
      assertEquals(HttpStatus.NOT_FOUND, result.getStatusCode());
    }

    @Test
    @DisplayName("returns 400 for path traversal with ..")
    void rejects400ForDotDot() throws Exception {
      final ResponseEntity<byte[]> result = controller.serveImage("../secret.txt");
      assertEquals(HttpStatus.BAD_REQUEST, result.getStatusCode());
    }

    @Test
    @DisplayName("returns 400 for path traversal with /")
    void rejects400ForSlash() throws Exception {
      final ResponseEntity<byte[]> result = controller.serveImage("subdir/file.png");
      assertEquals(HttpStatus.BAD_REQUEST, result.getStatusCode());
    }

    @Test
    @DisplayName("returns 400 for path traversal with backslash")
    void rejects400ForBackslash() throws Exception {
      final ResponseEntity<byte[]> result = controller.serveImage("sub\\file.png");
      assertEquals(HttpStatus.BAD_REQUEST, result.getStatusCode());
    }

    @Test
    @DisplayName("returns 400 for '..' without any slash (exercises the dotdot OR-branch)")
    void rejects400ForDotDotOnly() throws Exception {
      // No '/' or '\\' so the first two OR-conditions are false and the contains("..") branch
      // is the deciding one (L78).
      final ResponseEntity<byte[]> result = controller.serveImage("foo..bar.png");
      assertEquals(HttpStatus.BAD_REQUEST, result.getStatusCode());
    }

    @Test
    @DisplayName("returns 404 when the path exists but is a directory (not a regular file)")
    void returns404WhenPathIsDirectory() throws Exception {
      final String dirName = "dir_" + UUID.randomUUID();
      final Path subDir = imageDir.resolve(dirName);
      Files.createDirectory(subDir);
      // exists() is true but isRegularFile() is false → exercises the second OR-branch on L85
      final ResponseEntity<byte[]> result = controller.serveImage(dirName);
      assertEquals(HttpStatus.NOT_FOUND, result.getStatusCode());
    }

    @Test
    @DisplayName("returns 404 and logs 'directory does not exist' when imageDir is absent")
    void returns404WhenDirMissing() throws Exception {
      // Point the controller at a directory that does not exist so the else-branch (L92) runs.
      final Path ghostDir = imageDir.resolve("ghost_dir_" + UUID.randomUUID());
      final ImageController missingDirController = new ImageController(60, ghostDir.toString());

      final ResponseEntity<byte[]> result = missingDirController.serveImage("ghost.png");
      assertEquals(HttpStatus.NOT_FOUND, result.getStatusCode());
    }

    @Test
    @DisplayName("evictOldImages returns early when imageDir does not exist")
    void evictEarlyWhenDirMissing() throws Exception {
      // Controller pointed at a non-existent directory — evictOldImages must hit the isDirectory
      // guard (L108) and return without throwing.
      final Path ghostDir = imageDir.resolve("ghost_dir_" + UUID.randomUUID());
      final ImageController missingDirController = new ImageController(60, ghostDir.toString());

      final Method m = ImageController.class.getDeclaredMethod("evictOldImages");
      m.setAccessible(true);
      assertDoesNotThrow(
          () -> {
            try {
              m.invoke(missingDirController);
            } catch (Exception e) {
              throw new RuntimeException(e);
            }
          });
    }
  }

  @Nested
  @DisplayName("evictOldImages")
  class EvictOldImages {

    @Test
    @DisplayName("deletes files older than eviction threshold")
    void deletesOldFiles() throws Exception {
      final String filename = "evict_old_" + UUID.randomUUID() + ".png";
      final Path oldFile = createTestFile(filename, new byte[] {0x01});
      // Set last-modified time to 2 days ago
      final java.nio.file.attribute.FileTime oldTime =
          java.nio.file.attribute.FileTime.from(
              java.time.Instant.now().minus(java.time.Duration.ofDays(2)));
      Files.setLastModifiedTime(oldFile, oldTime);

      final ImageController shortEviction = new ImageController(1, imageDir.toString());
      final Method m = ImageController.class.getDeclaredMethod("evictOldImages");
      m.setAccessible(true);
      m.invoke(shortEviction);

      assertFalse(Files.exists(oldFile), "Old file should have been evicted");
    }

    @Test
    @DisplayName("logs (does not throw) when an individual old file cannot be deleted")
    void handlesUndeletableOldFile() throws Exception {
      // Put an old file directly under the isolated @TempDir, then make the dir read-only so the
      // per-file Files.delete() throws IOException — exercising the inner catch (L126-127).
      final Path lockedOld = imageDir.resolve("locked_" + UUID.randomUUID() + ".png");
      Files.write(lockedOld, new byte[] {0x06});
      final java.nio.file.attribute.FileTime oldTime =
          java.nio.file.attribute.FileTime.from(
              java.time.Instant.now().minus(java.time.Duration.ofDays(2)));
      Files.setLastModifiedTime(lockedOld, oldTime);

      final java.io.File imageDirFile = imageDir.toFile();
      final boolean dirLocked = imageDirFile.setWritable(false);
      try {
        org.junit.jupiter.api.Assumptions.assumeTrue(
            dirLocked && !imageDirFile.canWrite(),
            "Filesystem does not enforce read-only dir (likely running as root); "
                + "skipping delete-failure path");

        final ImageController shortEviction = new ImageController(1, imageDir.toString());
        final Method m = ImageController.class.getDeclaredMethod("evictOldImages");
        m.setAccessible(true);
        assertDoesNotThrow(
            () -> {
              try {
                m.invoke(shortEviction);
              } catch (Exception e) {
                throw new RuntimeException(e);
              }
            });
        assertTrue(Files.exists(lockedOld), "File survived because delete failed under read-only");
      } finally {
        // Restore write permission so JUnit's @TempDir cleanup can delete the directory.
        imageDirFile.setWritable(true);
      }
    }

    @Test
    @DisplayName("logs (does not throw) when the directory listing itself fails")
    void handlesDirListFailure() throws Exception {
      // Make the isolated @TempDir unreadable so Files.isDirectory() is still true but Files.list()
      // throws an IOException — exercising the outer catch (L130-131).
      final java.io.File imageDirFile = imageDir.toFile();
      final boolean denied = imageDirFile.setReadable(false);
      try {
        org.junit.jupiter.api.Assumptions.assumeTrue(
            denied && !imageDirFile.canRead(),
            "Filesystem does not enforce unreadable dir (likely running as root); "
                + "skipping list-failure path");

        final Method m = ImageController.class.getDeclaredMethod("evictOldImages");
        m.setAccessible(true);
        assertDoesNotThrow(
            () -> {
              try {
                m.invoke(controller);
              } catch (Exception e) {
                throw new RuntimeException(e);
              }
            });
      } finally {
        // Restore read permission so JUnit's @TempDir cleanup can delete the directory.
        imageDirFile.setReadable(true);
      }
    }

    @Test
    @DisplayName("keeps files newer than eviction threshold")
    void keepsNewFiles() throws Exception {
      final String filename = "keep_new_" + UUID.randomUUID() + ".png";
      final Path newFile = createTestFile(filename, new byte[] {0x02});

      final Method m = ImageController.class.getDeclaredMethod("evictOldImages");
      m.setAccessible(true);
      m.invoke(controller);

      assertTrue(Files.exists(newFile), "New file should not be deleted");
    }
  }
}
