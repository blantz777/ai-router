package com.lantz.airouter.tools;

import com.lantz.airouter.utils.ToolUtils;
import com.lantz.protocol.interfaces.ProgressContext;
import java.util.UUID;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * MCP tool: {@code deep_code_review}.
 *
 * <p>Passes source code through the Coder agent for improvement suggestions, then through both
 * Critic agents in parallel (Critic 1: correctness and bugs; Critic 2: design quality and
 * security). Returns a structured multi-part report.
 *
 * <p>The shared review pipeline ({@link ToolUtils#runReviewPipeline}) is used by this tool, {@link
 * ReviewFileTool}, and {@link ReviewDirectoryTool}, so it lives in {@link ToolUtils}.
 */
@Component
public class DeepCodeReviewTool {

  private static final Logger log = LoggerFactory.getLogger(DeepCodeReviewTool.class);

  private final ToolUtils toolUtils;

  /**
   * Creates a {@code DeepCodeReviewTool} backed by the shared pipeline utilities.
   *
   * @param toolUtils shared pipeline utilities (review, critique, chunking)
   */
  public DeepCodeReviewTool(final ToolUtils toolUtils) {
    this.toolUtils = toolUtils;
  }

  /**
   * Runs the source code through the full Coder + dual-Critic review pipeline.
   *
   * @param code source code snippet or full file to review
   * @return structured report: Coder improvements + Critic 1 (correctness) + Critic 2
   *     (design/security)
   * @throws IllegalArgumentException if {@code code} is blank
   */
  public String deepCodeReview(String code) {
    if (code == null || code.isBlank()) {
      throw new IllegalArgumentException("'code' is required.");
    }
    String memoryKey = "tool:review:" + UUID.randomUUID();
    log.info(
        "DeepCodeReviewTool.deepCodeReview: memoryKey={} codeLen={}", memoryKey, code.length());
    // Capture the progress sink on this thread before any sub-calls that may run on other threads.
    Consumer<String> progress = ProgressContext.get();
    progress.accept("⏳ Starting deep code review…");
    return toolUtils.runReviewPipeline(code, memoryKey, progress);
  }

  /**
   * Returns {@code true} if the prompt contains a code block and a review-intent keyword.
   *
   * @param prompt the user prompt to test
   * @return {@code true} if the prompt is a code-review request
   */
  public static boolean isCodeReviewRequest(final String prompt) {
    if (prompt == null || prompt.isBlank()) return false;
    final String lower = prompt.toLowerCase();
    final boolean hasReviewIntent =
        lower.contains("review")
            || lower.contains("critique")
            || lower.contains("check this code")
            || lower.contains("deep_code_review");
    final boolean hasCode = prompt.contains("```");
    return hasReviewIntent && hasCode;
  }
}
