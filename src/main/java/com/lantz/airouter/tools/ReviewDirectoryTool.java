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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Predicate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * MCP tool: {@code review_directory}.
 *
 * <p>Walks a directory on the router's local filesystem, collects all {@code .java} files, groups
 * them by package directory, splits large packages into sub-chunks via {@link
 * ToolUtils#buildChunks}, and runs the full Coder + dual-Critic review pipeline on each chunk via
 * {@link ToolUtils#runReviewPipeline}.
 */
@Component
@Order(4)
public class ReviewDirectoryTool implements RouterTool {

  private static final Logger log = LoggerFactory.getLogger(ReviewDirectoryTool.class);

  private final ToolUtils toolUtils;

  /**
   * Creates a {@code ReviewDirectoryTool} backed by the shared pipeline utilities.
   *
   * @param toolUtils shared pipeline utilities (review, critique, chunking)
   */
  public ReviewDirectoryTool(final ToolUtils toolUtils) {
    this.toolUtils = toolUtils;
  }

  @Override
  public String name() {
    return "review_directory";
  }

  @Override
  public String description() {
    return "Use this tool whenever the user asks you to review, audit, or analyse all "
        + "the source code in a project directory. "
        + "Walks the given directory on the router machine, groups .java files by package, "
        + "and runs the full Coder + dual-Critic review pipeline on each package. "
        + "Returns one report section per package. Expect several minutes for a typical project.";
  }

  @Override
  public List<ToolParameter> parameters() {
    return List.of(
        new ToolParameter(
            "path",
            "Path to the directory to review. Must start with one of: / (absolute), "
                + "./ (relative to working directory), ~/ (home directory), or pass . alone "
                + "to review the current working directory. "
                + "Examples: /home/user/project, ./src/main/java, ~/project, . "
                + "Pass the path exactly as given by the user without any modification."));
  }

  @Override
  public Predicate<String> matcher() {
    return ReviewDirectoryTool::isReviewDirectoryRequest;
  }

  @Override
  public ToolExecutor executor() {
    return (args, key) -> textContent(reviewDirectory(arg(args, "path")));
  }

  /**
   * Reviews all {@code .java} files under the given directory.
   *
   * @param path absolute path to the directory to review
   * @return one structured report section per package chunk
   * @throws IllegalArgumentException if {@code path} is blank or not a directory
   */
  public String reviewDirectory(String path) {
    if (path == null || path.isBlank()) {
      throw new IllegalArgumentException("'path' is required.");
    }

    Path root = Path.of(path);
    if (!Files.isDirectory(root)) {
      throw new IllegalArgumentException("Not a directory: " + path);
    }

    // Use walkFileTree throughout — it calls visitFileFailed() on AccessDeniedException
    // instead of propagating UncheckedIOException, so system dirs (e.g. /usr/sbin on macOS)
    // are silently skipped rather than aborting the entire walk.
    List<Path> allFiles = new ArrayList<>();
    try {
      Files.walkFileTree(
          root,
          new java.nio.file.SimpleFileVisitor<>() {
            @Override
            public java.nio.file.FileVisitResult visitFile(
                Path file, java.nio.file.attribute.BasicFileAttributes attrs) {
              if (file.getFileName() != null && file.getFileName().toString().endsWith(".java")) {
                allFiles.add(file);
              }
              return java.nio.file.FileVisitResult.CONTINUE;
            }

            @Override
            public java.nio.file.FileVisitResult visitFileFailed(Path file, IOException exc) {
              log.warn(
                  "ReviewDirectoryTool.reviewDirectory: skipping inaccessible path {} — {}",
                  file,
                  exc.getMessage());
              return java.nio.file.FileVisitResult.CONTINUE;
            }
          });
    } catch (IOException e) {
      throw new RuntimeException("Failed to walk directory: " + e.getMessage(), e);
    }
    allFiles.sort(null);

    if (allFiles.isEmpty()) {
      return "No .java files found under: " + path;
    }

    Map<Path, List<Path>> byPackage = new LinkedHashMap<>();
    for (Path file : allFiles) {
      byPackage.computeIfAbsent(file.getParent(), k -> new ArrayList<>()).add(file);
    }

    record ReviewChunk(String heading, String code) {}

    List<ReviewChunk> chunks = new ArrayList<>();
    for (Map.Entry<Path, List<Path>> entry : byPackage.entrySet()) {
      String pkgLabel = root.relativize(entry.getKey()).toString();
      if (pkgLabel.isEmpty()) pkgLabel = "(root)";
      List<String> pkgChunks = toolUtils.buildChunks(entry.getValue(), root);
      for (int ci = 0; ci < pkgChunks.size(); ci++) {
        String heading =
            pkgChunks.size() > 1
                ? "Package `" + pkgLabel + "` — part " + (ci + 1) + " of " + pkgChunks.size()
                : "Package `" + pkgLabel + "`";
        chunks.add(new ReviewChunk(heading, pkgChunks.get(ci)));
      }
    }

    String baseMemoryKey = "tool:dir:" + UUID.randomUUID();
    log.info(
        "ReviewDirectoryTool.reviewDirectory: {} files, {} packages, {} chunks — path={}",
        allFiles.size(),
        byPackage.size(),
        chunks.size(),
        path);

    StringBuilder report = new StringBuilder();
    report.append("# Project Directory Review\n\n");
    report.append("**Path:** `").append(path).append("`  \n");
    report.append("**Packages:** ").append(byPackage.size());
    report.append("  |  **Review chunks:** ").append(chunks.size());
    report.append("  |  **Files:** ").append(allFiles.size()).append("\n\n");
    report.append("**Files reviewed:**\n");
    for (Path file : allFiles) {
      report.append("- `").append(root.relativize(file)).append("`\n");
    }
    report.append("\n");

    // Capture the progress sink on this thread before any sub-calls that may run on other threads.
    Consumer<String> progress = ProgressContext.get();
    for (int i = 0; i < chunks.size(); i++) {
      ReviewChunk chunk = chunks.get(i);
      log.info(
          "ReviewDirectoryTool.reviewDirectory: chunk {}/{} — {}",
          i + 1,
          chunks.size(),
          chunk.heading());
      progress.accept(
          "⏳ Reviewing chunk " + (i + 1) + " of " + chunks.size() + ": " + chunk.heading() + "…");
      String chunkMemoryKey = baseMemoryKey + ":chunk:" + (i + 1) + ":" + chunks.size();
      String review = toolUtils.runReviewPipeline(chunk.code(), chunkMemoryKey, progress);
      report.append("---\n\n");
      report.append("## ").append(chunk.heading()).append("\n\n");
      report.append(review).append("\n\n");
    }

    return report.toString();
  }

  /**
   * Returns {@code true} if the prompt requests a directory-wide code review.
   *
   * @param prompt the user prompt to test
   * @return {@code true} if the prompt is a directory review request
   */
  public static boolean isReviewDirectoryRequest(final String prompt) {
    if (prompt == null || prompt.isBlank()) return false;
    final String lower = prompt.toLowerCase();
    final boolean hasVerb =
        lower.contains("review directory")
            || lower.contains("review folder")
            || lower.contains("review the directory")
            || lower.contains("review the project")
            || lower.contains("review_directory")
            || lower.contains("audit")
            || lower.contains("analyse")
            || lower.contains("analyze");
    final boolean hasPath =
        prompt.matches("(?s).*(?:~/|\\./|/)[\\w.~-]+(?:/[\\w.~-]+)*.*")
            || prompt.matches("(?s).*(\\s|:)\\.(\\s|$).*");
    return hasVerb && hasPath;
  }
}
