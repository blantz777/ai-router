package com.lantz.airouter.tools;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.lantz.airouter.utils.ClusterTools;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
@DisplayName("DeepCodeReviewTool")
class DeepCodeReviewToolTest {

  @Mock private ClusterTools clusterTools;
  private DeepCodeReviewTool tool;

  @BeforeEach
  void setUp() {
    tool = new DeepCodeReviewTool(clusterTools);
  }

  @Test
  @DisplayName("delegates to clusterTools.runReviewPipeline")
  void delegates() {
    when(clusterTools.runReviewPipeline(any(), any(), any())).thenReturn("review result");
    String result = tool.deepCodeReview("int x = 1;");
    assertAll(
        () -> assertEquals("review result", result),
        () -> verify(clusterTools).runReviewPipeline(eq("int x = 1;"), any(), any()));
  }

  @Test
  @DisplayName("throws on null code")
  void throwsOnNull() {
    assertThrows(IllegalArgumentException.class, () -> tool.deepCodeReview(null));
  }

  @Test
  @DisplayName("throws on blank code")
  void throwsOnBlank() {
    assertThrows(IllegalArgumentException.class, () -> tool.deepCodeReview("  "));
  }
}
