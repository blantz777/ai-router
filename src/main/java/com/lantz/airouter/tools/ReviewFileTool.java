package com.lantz.airouter.tools;

import com.lantz.airouter.utils.ToolUtils;
import com.lantz.protocol.interfaces.ProgressContext;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * MCP tool: {@code review_file}.
 *
 * <p>Reads a single source file from the router's local filesystem, splits it into chunks if needed
 * via {@link ToolUtils#buildChunks}, and runs the full Coder + dual-Critic review pipeline on each
 * chunk via {@link ToolUtils#runReviewPipeline}.
 */
@Component
public class ReviewFileTool {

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
