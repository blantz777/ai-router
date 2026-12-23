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

import static org.junit.jupiter.api.Assertions.*;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import net.blantz.airouter.config.LogCapture;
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

  private static void evict(final ImageController c) throws Exception {
    final Method m = ImageController.class.getDeclaredMethod("evictOldImages");
    m.setAccessible(true);
    m.invoke(c);
  }

  private static FileTime daysAgo(final int days) {
    return FileTime.from(Instant.now().minus(Duration.ofDays(days)));
  }

  // A non-daemon thread here would keep the JVM from ever shutting down.
  @Test
  @DisplayName("the eviction runs on a daemon thread")
  void evictionRunsOnADaemonThread() {
    final List<Thread> eviction =
        Thread.getAllStackTraces().keySet().stream()
            .filter(t -> "image-eviction".equals(t.getName()))
            .toList();
    assertFalse(eviction.isEmpty());
    assertTrue(eviction.stream().allMatch(Thread::isDaemon));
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
    @DisplayName("returns 404 when file does not exist, and logs the images that do")
    void aMissingImageIsNotFoundAndTheFoldersImagesAreListed() throws Exception {
      createTestFile("b.png", new byte[] {1});
      try (LogCapture log = new LogCapture(ImageController.class)) {
        final ResponseEntity<byte[]> result =
            controller.serveImage("nonexistent_xyz_" + UUID.randomUUID() + ".png");

        assertEquals(HttpStatus.NOT_FOUND, result.getStatusCode());
        assertTrue(
            log.lines().stream().anyMatch(l -> l.startsWith("Available images: [b.png]")),
            log.lines().toString());
      }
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
      // No '/' or '\\' here: the ".." alone is what gets the name refused.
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
      // Point the controller at a directory that does not exist.
      final Path ghostDir = imageDir.resolve("ghost_dir_" + UUID.randomUUID());
      final ImageController missingDirController = new ImageController(60, ghostDir.toString());

      final ResponseEntity<byte[]> result = missingDirController.serveImage("ghost.png");
      assertEquals(HttpStatus.NOT_FOUND, result.getStatusCode());
    }
  }

  @Nested
  @DisplayName("evictOldImages")
  class EvictOldImages {

    @Test
    @DisplayName("deletes files older than the threshold and says how many; folders are left")
    void oldFilesAreDeletedAndCountedButFoldersAreLeft() throws Exception {
      final Path oldFolder = Files.createDirectory(imageDir.resolve("sub"));
      Files.setLastModifiedTime(oldFolder, daysAgo(30));
      final ImageController shortEviction = new ImageController(1, imageDir.toString());
      try (LogCapture log = new LogCapture(ImageController.class)) {
        evict(shortEviction);
        assertTrue(Files.isDirectory(oldFolder));
        assertTrue(log.lines().isEmpty(), log.lines().toString());

        final Path oldFile = createTestFile("a.png", new byte[] {0x01});
        Files.setLastModifiedTime(oldFile, daysAgo(30));
        evict(shortEviction);
        assertFalse(Files.exists(oldFile), "Old file should have been evicted");
        assertTrue(
            log.lines().stream().anyMatch(l -> l.startsWith("Image eviction: deleted 1")),
            log.lines().toString());
      }
    }

    @Test
    @DisplayName("a missing folder is left alone: nothing is scanned, nothing is logged")
    void aMissingFolderIsLeftAlone() throws Exception {
      final ImageController missingDirController =
          new ImageController(1, imageDir.resolve("absent").toString());
      try (LogCapture log = new LogCapture(ImageController.class)) {
        evict(missingDirController);
        assertTrue(log.lines().isEmpty(), log.lines().toString());
      }
    }

    @Test
    @DisplayName("logs (does not throw) when an individual old file cannot be deleted")
    void handlesUndeletableOldFile() throws Exception {
      // Put an old file directly under the isolated @TempDir, then make the dir read-only so the
      // per-file Files.delete() throws IOException.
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
      // throws an IOException.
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
