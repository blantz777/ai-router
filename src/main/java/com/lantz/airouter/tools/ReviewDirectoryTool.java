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
import org.jspecify.annotations.NonNull;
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

  private record ReviewChunk(String heading, String code) {}

  /**
   * Reviews all {@code .java} files under the given directory.
   *
   * @param path absolute path to the directory to review
   * @return one structured report section per package chunk
   * @throws IllegalArgumentException if {@code path} is blank or not a directory
   */
  public String reviewDirectory(final String path) {
    if (path == null || path.isBlank()) throw new IllegalArgumentException("'path' is required.");
    final Path root = Path.of(path);
    if (!Files.isDirectory(root)) throw new IllegalArgumentException("Not a directory: " + path);

    final List<Path> files = collectJavaFiles(root);
    if (files.isEmpty()) return "No .java files found under: " + path;

    final List<ReviewChunk> chunks = buildReviewChunks(files, root);
    final String baseMemoryKey = "tool:dir:" + UUID.randomUUID();
    log.info(
        "ReviewDirectoryTool.reviewDirectory: {} files, {} chunks — path={}",
        files.size(),
        chunks.size(),
        path);

    return buildReportHeader(path, root, files, chunks.size())
        + reviewChunks(chunks, baseMemoryKey, ProgressContext.get());
  }

  private List<Path> collectJavaFiles(final Path root) {
    // walkFileTree calls visitFileFailed() on AccessDeniedException instead of propagating
    // UncheckedIOException, so system dirs (e.g. /usr/sbin on macOS) are silently skipped.
    final List<Path> files = new ArrayList<>();
    try {
      Files.walkFileTree(
          root,
          new java.nio.file.SimpleFileVisitor<>() {
            @Override
            public java.nio.file.@NonNull FileVisitResult visitFile(
                final @NonNull Path file,
                final java.nio.file.attribute.@NonNull BasicFileAttributes attrs) {
              if (file.getFileName() != null && file.getFileName().toString().endsWith(".java"))
                files.add(file);
              return java.nio.file.FileVisitResult.CONTINUE;
            }

            @Override
            public java.nio.file.@NonNull FileVisitResult visitFileFailed(
                final @NonNull Path file, final @NonNull IOException exc) {
              log.warn(
                  "ReviewDirectoryTool: skipping inaccessible path {} — {}",
                  file,
                  exc.getMessage());
              return java.nio.file.FileVisitResult.CONTINUE;
            }
          });
    } catch (IOException e) {
      throw new RuntimeException("Failed to walk directory: " + e.getMessage(), e);
    }
    files.sort(null);
    return files;
  }

  private List<ReviewChunk> buildReviewChunks(final List<Path> files, final Path root) {
    final Map<Path, List<Path>> byPackage = new LinkedHashMap<>();
    for (final Path file : files)
      byPackage.computeIfAbsent(file.getParent(), k -> new ArrayList<>()).add(file);

    final List<ReviewChunk> chunks = new ArrayList<>();
    for (final Map.Entry<Path, List<Path>> entry : byPackage.entrySet()) {
      String pkgLabel = root.relativize(entry.getKey()).toString();
      if (pkgLabel.isEmpty()) pkgLabel = "(root)";
      final List<String> pkgChunks = toolUtils.buildChunks(entry.getValue(), root);
      for (int ci = 0; ci < pkgChunks.size(); ci++) {
        final String heading =
            pkgChunks.size() > 1
                ? "Package `" + pkgLabel + "` — part " + (ci + 1) + " of " + pkgChunks.size()
                : "Package `" + pkgLabel + "`";
        chunks.add(new ReviewChunk(heading, pkgChunks.get(ci)));
      }
    }
    return chunks;
  }

  private String buildReportHeader(
      final String path, final Path root, final List<Path> files, final int chunkCount) {
    final long packageCount = files.stream().map(Path::getParent).distinct().count();
    final StringBuilder sb = new StringBuilder();
    sb.append("# Project Directory Review\n\n");
    sb.append("**Path:** `").append(path).append("`  \n");
    sb.append("**Packages:** ").append(packageCount);
    sb.append("  |  **Review chunks:** ").append(chunkCount);
    sb.append("  |  **Files:** ").append(files.size()).append("\n\n");
    sb.append("**Files reviewed:**\n");
    for (final Path file : files) sb.append("- `").append(root.relativize(file)).append("`\n");
    sb.append("\n");
    return sb.toString();
  }

  private String reviewChunks(
      final List<ReviewChunk> chunks, final String baseMemoryKey, final Consumer<String> progress) {
    final StringBuilder sb = new StringBuilder();
    for (int i = 0; i < chunks.size(); i++) {
      final ReviewChunk chunk = chunks.get(i);
      log.info(
          "ReviewDirectoryTool.reviewDirectory: chunk {}/{} — {}",
          i + 1,
          chunks.size(),
          chunk.heading());
      progress.accept(
          "⏳ Reviewing chunk " + (i + 1) + " of " + chunks.size() + ": " + chunk.heading() + "…");
      final String chunkMemoryKey = baseMemoryKey + ":chunk:" + (i + 1) + ":" + chunks.size();
      final String review = toolUtils.runReviewPipeline(chunk.code(), chunkMemoryKey, progress);
      sb.append("---\n\n## ").append(chunk.heading()).append("\n\n").append(review).append("\n\n");
    }
    return sb.toString();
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
