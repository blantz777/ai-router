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
@DisplayName("ReviewFileTool")
class ReviewFileToolTest {

  @Mock private ToolUtils toolUtils;
  private ReviewFileTool tool;

  @BeforeEach
  void setUp() {
    tool = new ReviewFileTool(toolUtils);
  }

  @Test
  @DisplayName("reviews a single file")
  void reviewsSingleFile(@TempDir Path tempDir) throws Exception {
    Path file = tempDir.resolve("Foo.java");
    Files.writeString(file, "public class Foo {}");
    when(toolUtils.buildChunks(any(), any())).thenReturn(List.of("public class Foo {}"));
    when(toolUtils.runReviewPipeline(any(), any(), any())).thenReturn("review result");

    String result = tool.reviewFile(file.toString());

    assertAll(
        () -> assertTrue(result.contains("File Review")),
        () -> assertTrue(result.contains("review result")));
  }

  @Test
  @DisplayName("throws when path is null")
  void throwsOnNull() {
    assertThrows(IllegalArgumentException.class, () -> tool.reviewFile(null));
  }

  @Test
  @DisplayName("throws when path is blank")
  void throwsOnBlank() {
    assertThrows(IllegalArgumentException.class, () -> tool.reviewFile("  "));
  }

  @Test
  @DisplayName("throws when path is not a file")
  void throwsOnDirectory(@TempDir Path tempDir) {
    assertThrows(IllegalArgumentException.class, () -> tool.reviewFile(tempDir.toString()));
  }

  @Test
  @DisplayName("throws when file does not exist")
  void throwsOnMissing() {
    assertThrows(
        IllegalArgumentException.class, () -> tool.reviewFile("/nonexistent/path/Foo.java"));
  }
}
