package com.lantz.airouter.tools;

import static com.lantz.airouter.utils.ClusterMcpTools.arg;
import static com.lantz.airouter.utils.ClusterMcpTools.textContent;

import com.lantz.airouter.utils.ToolUtils;
import com.lantz.mcpserver.ToolExecutor;
import com.lantz.mcpserver.pojo.ToolParameter;
import com.lantz.protocol.interfaces.ProgressContext;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Predicate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.annotation.Order;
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
@Order(2)
public class DeepCodeReviewTool implements RouterTool {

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

  @Override
  public String name() {
    return "deep_code_review";
  }

  @Override
  public String description() {
    return "Use this tool whenever the user asks you to review, critique, analyse, or "
        + "check source code for quality, bugs, or improvements. "
        + "Passes the code through a Coder agent for improvement suggestions, then "
        + "through two Critic agents in parallel (Critic 1: correctness and bugs; "
        + "Critic 2: design quality and security). "
        + "Returns a structured multi-part report. "
        + "For reviewing an entire project directory use review_directory instead.";
  }

  @Override
  public Predicate<String> matcher() {
    return this::isCodeReviewRequest;
  }

  @Override
  public List<ToolParameter> parameters() {
    return List.of(
        new ToolParameter(
            "code",
            "The complete source code to review — paste the full file or the relevant snippet."));
  }

  @Override
  public ToolExecutor executor() {
    return (args, key) -> textContent(deepCodeReview(arg(args, "code")));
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
  public boolean isCodeReviewRequest(final String prompt) {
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
