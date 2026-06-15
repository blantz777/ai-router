package com.lantz.airouter.tools;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.lantz.airouter.utils.ToolUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
@DisplayName("DeepCodeReviewTool")
class DeepCodeReviewToolTest {

  @Mock private ToolUtils toolUtils;
  private DeepCodeReviewTool tool;

  @BeforeEach
  void setUp() {
    tool = new DeepCodeReviewTool(toolUtils);
  }

  @Test
  @DisplayName("delegates to clusterTools.runReviewPipeline")
  void delegates() {
    when(toolUtils.runReviewPipeline(any(), any(), any())).thenReturn("review result");
    String result = tool.deepCodeReview("int x = 1;");
    assertAll(
        () -> assertEquals("review result", result),
        () -> verify(toolUtils).runReviewPipeline(eq("int x = 1;"), any(), any()));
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

  @Test
  @DisplayName("isCodeReviewRequest: false for null and blank prompts")
  void isCodeReviewNullBlank() {
    assertAll(
        () -> assertFalse(DeepCodeReviewTool.isCodeReviewRequest(null)),
        () -> assertFalse(DeepCodeReviewTool.isCodeReviewRequest("   ")));
  }

  @Test
  @DisplayName("isCodeReviewRequest: true when both review intent and a code fence are present")
  void isCodeReviewTrue() {
    assertTrue(DeepCodeReviewTool.isCodeReviewRequest("please review this ```int x=1;```"));
  }

  @Test
  @DisplayName("isCodeReviewRequest: false when intent is present but there is no code fence")
  void isCodeReviewIntentNoCode() {
    assertFalse(DeepCodeReviewTool.isCodeReviewRequest("please review my approach"));
  }

  @Test
  @DisplayName("isCodeReviewRequest: false when a code fence is present but no review intent")
  void isCodeReviewCodeNoIntent() {
    assertFalse(DeepCodeReviewTool.isCodeReviewRequest("here is ```int x=1;```"));
  }
}
