package com.lantz.airouter.tools;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.lantz.airouter.utils.ClusterTools;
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

  @Mock private ClusterTools clusterTools;
  private ReviewDirectoryTool tool;

  @BeforeEach
  void setUp() {
    tool = new ReviewDirectoryTool(clusterTools);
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
    when(clusterTools.buildChunks(any(), any())).thenReturn(List.of("public class Foo {}"));
    when(clusterTools.runReviewPipeline(any(), any(), any())).thenReturn("review result");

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
}
