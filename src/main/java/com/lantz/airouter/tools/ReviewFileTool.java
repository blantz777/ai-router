package com.lantz.airouter.tools;

import static com.lantz.airouter.utils.ClusterMcpTools.arg;
import static com.lantz.airouter.utils.ClusterMcpTools.textContent;

import com.lantz.airouter.utils.ToolUtils;
import com.lantz.mcpserver.ToolExecutor;
import com.lantz.mcpserver.pojo.ToolParameter;
import com.lantz.protocol.interfaces.ProgressContext;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Predicate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * MCP tool: {@code review_file}.
 *
 * <p>Reads a single source file from the router's local filesystem, splits it into chunks if needed
 * via {@link ToolUtils#buildChunks}, and runs the full Coder + dual-Critic review pipeline on each
 * chunk via {@link ToolUtils#runReviewPipeline}.
 */
@Component
@Order(3)
public class ReviewFileTool implements RouterTool {

  private static final Logger log = LoggerFactory.getLogger(ReviewFileTool.class);

  private final ToolUtils toolUtils;

  /**
   * Creates a {@code ReviewFileTool} backed by the shared pipeline utilities.
   *
   * @param toolUtils shared pipeline utilities (review, critique, chunking)
   */
  public ReviewFileTool(final ToolUtils toolUtils) {
    this.toolUtils = toolUtils;
  }

  @Override
  public String name() {
    return "review_file";
  }

  @Override
  public String description() {
    return "Use this tool whenever the user asks you to review, analyse, or check a "
        + "single source file. "
        + "Reads the file from the router machine's filesystem and runs the full "
        + "Coder improvement pass + dual-Critic review pipeline on it. "
        + "For reviewing an entire project directory use review_directory instead.";
  }

  @Override
  public List<ToolParameter> parameters() {
    return List.of(
        new ToolParameter(
            "path",
            "Path to the file to review. Must start with one of: / (absolute), "
                + "./ (relative to working directory), or ~/ (home directory). "
                + "Examples: /home/user/project/Foo.java, ./src/main/java/Foo.java, ~/project/Foo.java. "
                + "Pass the path exactly as given by the user without any modification."));
  }

  @Override
  public Predicate<String> matcher() {
    return ReviewFileTool::isReviewFileRequest;
  }

  @Override
  public ToolExecutor executor() {
    return (args, key) -> textContent(reviewFile(arg(args, "path")));
  }

  /**
   * Reviews a single source file.
   *
   * @param path absolute path to the file to review
   * @return structured review report with coder suggestions and critic findings
   * @throws IllegalArgumentException if {@code path} is blank or does not point to a regular file
   */
  public String reviewFile(String path) {
    if (path == null || path.isBlank()) throw new IllegalArgumentException("'path' is required.");

    Path file = Path.of(path);
    if (!Files.isRegularFile(file)) throw new IllegalArgumentException("Not a file: " + path);

    // Capture the progress sink on this thread before any sub-calls that may run on other threads.
    Consumer<String> progress = ProgressContext.get();
    progress.accept("⏳ Reading " + file.getFileName() + "…");

    String content;
    try {
      content = Files.readString(file);
    } catch (IOException e) {
      throw new RuntimeException("Cannot read file: " + e.getMessage(), e);
    }

    List<String> chunks =
        toolUtils.buildChunks(List.of(file), file.getParent() != null ? file.getParent() : file);

    StringBuilder report = new StringBuilder();
    report.append("# File Review\n\n");
    report.append("**File:** `").append(path).append("`  \n");
    report.append("**Size:** ").append(content.length()).append(" chars");
    report.append("  |  **Parts:** ").append(chunks.size()).append("\n\n");

    String baseMemoryKey = "tool:file:" + UUID.randomUUID();
    for (int i = 0; i < chunks.size(); i++) {
      String heading =
          chunks.size() > 1
              ? "`" + file.getFileName() + "` — part " + (i + 1) + " of " + chunks.size()
              : "`" + file.getFileName() + "`";
      log.info(
          "ReviewFileTool.reviewFile: chunk {}/{} — {} ({})",
          i + 1,
          chunks.size(),
          path,
          chunks.get(i).length());
      String review =
          toolUtils.runReviewPipeline(
              chunks.get(i), baseMemoryKey + ":chunk:" + (i + 1) + ":" + chunks.size(), progress);
      report.append("---\n\n## ").append(heading).append("\n\n").append(review).append("\n\n");
    }

    return report.toString();
  }

  /**
   * Returns {@code true} if the prompt requests a single-file code review.
   *
   * @param prompt the user prompt to test
   * @return {@code true} if the prompt is a single-file review request
   */
  public static boolean isReviewFileRequest(final String prompt) {
    if (prompt == null || prompt.isBlank()) return false;
    final String lower = prompt.toLowerCase();
    final boolean hasVerb =
        lower.contains("review file")
            || lower.contains("review_file")
            || lower.contains("review this file")
            || lower.contains("check file")
            || lower.contains("analyse file")
            || lower.contains("analyze file");
    final boolean hasPath = prompt.matches("(?s).*(?:~/|\\./|/)[\\w.~-]+(?:/[\\w.~-]+)*.*");
    return hasVerb && hasPath;
  }
}
