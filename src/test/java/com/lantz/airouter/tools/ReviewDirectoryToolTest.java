package com.lantz.airouter.tools;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.lantz.airouter.utils.ToolUtils;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
@DisplayName("ReviewDirectoryTool")
class ReviewDirectoryToolTest {

  @Mock private ToolUtils toolUtils;
  private ReviewDirectoryTool tool;

  @BeforeEach
  void setUp() {
    tool = new ReviewDirectoryTool(toolUtils);
  }

  @Test
  @DisplayName("returns message when no java files found")
  void noJavaFiles(@TempDir Path tempDir) {
    String result = tool.reviewDirectory(tempDir.toString());
    assertTrue(result.contains("No .java files"));
  }

  @Test
  @DisplayName("reviews java files in directory")
  void reviewsJavaFiles(@TempDir Path tempDir) throws Exception {
    Files.writeString(tempDir.resolve("Foo.java"), "public class Foo {}");
    when(toolUtils.buildChunks(any(), any())).thenReturn(List.of("public class Foo {}"));
    when(toolUtils.runReviewPipeline(any(), any(), any())).thenReturn("review result");

    String result = tool.reviewDirectory(tempDir.toString());

    assertAll(
        () -> assertTrue(result.contains("Project Directory Review")),
        () -> assertTrue(result.contains("review result")));
  }

  @Test
  @DisplayName("throws when path is null")
  void throwsOnNull() {
    assertThrows(IllegalArgumentException.class, () -> tool.reviewDirectory(null));
  }

  @Test
  @DisplayName("throws when path is blank")
  void throwsOnBlank() {
    assertThrows(IllegalArgumentException.class, () -> tool.reviewDirectory("  "));
  }

  @Test
  @DisplayName("throws when path does not exist")
  void throwsOnMissing() {
    assertThrows(
        IllegalArgumentException.class, () -> tool.reviewDirectory("/nonexistent/path/xyz"));
  }

  @Test
  @DisplayName("emits per-part headings when a package splits into multiple chunks")
  void multiChunkHeadings(@TempDir Path tempDir) throws Exception {
    Files.writeString(tempDir.resolve("Foo.java"), "public class Foo {}");
    Files.writeString(tempDir.resolve("Bar.java"), "public class Bar {}");
    // Two chunks for the single (root) package → exercises the chunks.size() > 1 heading branch.
    when(toolUtils.buildChunks(any(), any())).thenReturn(List.of("chunk one", "chunk two"));
    when(toolUtils.runReviewPipeline(any(), any(), any())).thenReturn("review result");

    String result = tool.reviewDirectory(tempDir.toString());

    assertAll(
        () -> assertTrue(result.contains("part 1 of 2"), "first part heading"),
        () -> assertTrue(result.contains("part 2 of 2"), "second part heading"),
        () -> verify(toolUtils, times(2)).runReviewPipeline(any(), any(), any()));
  }

  @Test
  @DisplayName("labels a sub-package by its relative path (non-empty pkgLabel branch)")
  void labelsSubPackageByRelativePath(@TempDir Path tempDir) throws Exception {
    // A .java file in a SUBDIRECTORY makes root.relativize(parent) non-empty, so the
    // pkgLabel.isEmpty() guard takes its false branch (the package keeps its relative label).
    Path sub = tempDir.resolve("com").resolve("example");
    Files.createDirectories(sub);
    Files.writeString(sub.resolve("Nested.java"), "public class Nested {}");
    when(toolUtils.buildChunks(any(), any())).thenReturn(List.of("public class Nested {}"));
    when(toolUtils.runReviewPipeline(any(), any(), any())).thenReturn("review result");

    String result = tool.reviewDirectory(tempDir.toString());

    assertAll(
        () ->
            assertTrue(result.contains("Package `com/example`"), "relative package label emitted"),
        () -> assertTrue(result.contains("review result")));
  }

  @Test
  @DisplayName("skips an inaccessible subdirectory via visitFileFailed instead of aborting")
  void skipsInaccessibleDirectory(@TempDir Path tempDir) throws Exception {
    Files.writeString(tempDir.resolve("Ok.java"), "public class Ok {}");
    Path locked = tempDir.resolve("locked");
    Files.createDirectory(locked);
    Files.writeString(locked.resolve("Hidden.java"), "public class Hidden {}");

    java.io.File lockedFile = locked.toFile();
    boolean denied = lockedFile.setReadable(false) && lockedFile.setExecutable(false);
    org.junit.jupiter.api.Assumptions.assumeTrue(
        denied && !lockedFile.canRead(),
        "Filesystem does not enforce unreadable dir (likely running as root)");

    when(toolUtils.buildChunks(any(), any())).thenReturn(List.of("public class Ok {}"));
    when(toolUtils.runReviewPipeline(any(), any(), any())).thenReturn("review result");

    try {
      String result = tool.reviewDirectory(tempDir.toString());
      assertAll(
          () -> assertTrue(result.contains("Project Directory Review")),
          () -> assertTrue(result.contains("Ok.java")));
    } finally {
      lockedFile.setReadable(true);
      lockedFile.setExecutable(true);
    }
  }
}
