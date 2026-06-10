package com.lantz.airouter.utils;

import com.lantz.airouter.agents.CoderAgent;
import com.lantz.airouter.agents.Critic1Agent;
import com.lantz.airouter.agents.Critic2Agent;
import com.lantz.airouter.agents.FastAgent;
import com.lantz.protocol.interfaces.ProgressContext;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.service.TokenStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Shared agent-orchestration pipelines used by two or more MCP tools.
 *
 * <p>Methods here are reused across multiple tool classes:
 *
 * <ul>
 *   <li>{@link #runReviewPipeline} — Coder and both Critics run concurrently on the same code;
 *       called by {@link com.lantz.airouter.tools.DeepCodeReviewTool}, {@link
 *       com.lantz.airouter.tools.ReviewFileTool}, and {@link
 *       com.lantz.airouter.tools.ReviewDirectoryTool}.
 *   <li>{@link #parallelCriticReview} — runs Critic 1 and Critic 2 concurrently; called by {@link
 *       #runReviewPipeline} and {@link com.lantz.airouter.tools.GenerateWithPlanTool}.
 *   <li>{@link #buildChunks} — splits source files into context-sized chunks; called by {@link
 *       com.lantz.airouter.tools.ReviewFileTool} and {@link
 *       com.lantz.airouter.tools.ReviewDirectoryTool}.
 *   <li>{@link #collectStream} — blocks on a {@link TokenStream} until generation completes; used
 *       broadly including from {@link com.lantz.airouter.service.ClusterService}.
 * </ul>
 *
 * <p>The {@link com.lantz.airouter.agents.PlannerAgent} has moved to {@link
 * com.lantz.airouter.tools.GenerateWithPlanTool}, which is the only tool that requires it.
 * Tool-specific logic (prompt detection, entry-point methods) lives in the individual tool classes
 * under {@code com.lantz.airouter.tools}.
 */
@Component("clusterTools")
public class ToolUtils {

  private static final Logger log = LoggerFactory.getLogger(ToolUtils.class);

  /**
   * Maximum characters per review chunk sent to the sub-agent models. 4 000 chars ≈ 1 000 tokens —
   * fits inside the 8 192-token context windows of the coder and critic models with room for the
   * system prompt and the response.
   */
  public static final int MAX_CHUNK_CHARS = 4_000;

  // ── Sub-agents used by the shared review pipelines ────────────────────────
  private final CoderAgent coderAgent;
  private final Critic1Agent critic1Agent;
  private final Critic2Agent critic2Agent;
  private final FastAgent fastAgent;

  /**
   * Creates a {@code ToolUtils} with the agents required for the shared review pipelines.
   *
   * @param coderAgent used for the coder suggestion pass in the review pipeline
   * @param critic1Agent correctness reviewer, runs in parallel in {@link #parallelCriticReview}
   * @param critic2Agent design/security reviewer, runs in parallel in {@link #parallelCriticReview}
   * @param fastAgent fast 7b model used for lightweight analysis
   */
  public ToolUtils(
      CoderAgent coderAgent,
      Critic1Agent critic1Agent,
      Critic2Agent critic2Agent,
      FastAgent fastAgent) {
    this.coderAgent = coderAgent;
    this.critic1Agent = critic1Agent;
    this.critic2Agent = critic2Agent;
    this.fastAgent = fastAgent;
  }

  // =========================================================================
  // Shared pipelines
  // =========================================================================

  /**
   * Runs the Coder and both Critics concurrently on the given code. Uses the current thread's
   * {@link ProgressContext} for progress messages.
   *
   * @param code source code to review
   * @param memoryKey LangChain4j memory key shared by all sub-agent calls in this invocation
   * @return formatted report with coder suggestions and both critic reviews
   */
  public String runReviewPipeline(String code, String memoryKey) {
    return runReviewPipeline(code, memoryKey, ProgressContext.get());
  }

  /**
   * Extracts a human-readable chunk label from a memory key of the form {@code …:chunk:N:T},
   * returning {@code ": part N/T"} (e.g. {@code ": part 2/5"}). Returns an empty string if the key
   * contains no {@code :chunk:} segment, so callers can append it unconditionally.
   */
  private static String getChunkFromMemoryKey(String memoryKey) {
    int index = memoryKey.indexOf(":chunk:");
    if (index < 0) return "";
    String rest = memoryKey.substring(index + 7); // "N:T" or legacy "N"
    int sep = rest.indexOf(':');
    if (sep >= 0) {
      return ": part " + rest.substring(0, sep) + "/" + rest.substring(sep + 1);
    }
    return ": part " + rest; // legacy key without total — degrades gracefully
  }

  /**
   * Runs the Coder and both Critics concurrently on the same source code, then merges their
   * reports. All three agents start simultaneously — Coder on its dedicated node (qwen2.5-coder:7b,
   * 10.0.1.248) and Critics on the M4 Mini (qwen2.5:7b, 10.0.1.251) — so wall-clock time is bounded
   * by the slowest of the three rather than their sum.
   *
   * <p>Used by {@link com.lantz.airouter.tools.DeepCodeReviewTool}, {@link
   * com.lantz.airouter.tools.ReviewFileTool}, and {@link
   * com.lantz.airouter.tools.ReviewDirectoryTool}.
   *
   * @param code source code to review
   * @param memoryKey LangChain4j memory key shared by all sub-agent calls in this invocation
   * @param progress progress sink captured once on the calling thread; used throughout the pipeline
   * @return formatted report with coder suggestions and both critic reviews
   */
  public String runReviewPipeline(String code, String memoryKey, Consumer<String> progress) {
    String safe = escapeBraces(code);
    String chunk = getChunkFromMemoryKey(memoryKey);

    progress.accept("⏳ Coder and Critics reviewing in parallel" + chunk + "...");
    log.info(
        "ToolUtils.runReviewPipeline: all 3 agents start — memoryKey={} codeLen={}",
        memoryKey,
        code.length());

    // Each agent gets a unique memory key suffix so concurrent calls never read or write
    // the same chat-memory slot simultaneously. Critics use reviewBlocking() (non-streaming)
    // to avoid the LangChain4j streaming-callback cross-wiring bug that occurs when multiple
    // TokenStream instances are active at the same time. Critics finish in 1-2 min on their own
    // and no longer need streaming to avoid timeouts.
    String coderKey = memoryKey + ":coder";
    String c1Key = memoryKey + ":c1";
    String c2Key = memoryKey + ":c2";

    CompletableFuture<String> coderFuture =
        CompletableFuture.supplyAsync(
                () -> {
                  log.info("ToolUtils.runReviewPipeline: Coder → start");
                  String result =
                      collectStream(
                          coderAgent.code(
                              coderKey,
                              "Review the following code. List concrete improvement suggestions as"
                                  + " short bullet points — do NOT rewrite the code, only list"
                                  + " issues and suggestions:\n\n"
                                  + safe));
                  log.info("ToolUtils.runReviewPipeline: Coder → done ({}c)", result.length());
                  return result;
                })
            .exceptionally(
                ex -> {
                  log.warn("ToolUtils.runReviewPipeline: Coder → failed: {}", ex.getMessage());
                  return "*(Coder unavailable: " + ex.getMessage() + ")*";
                });

    CompletableFuture<String> c1 =
        CompletableFuture.supplyAsync(
                () -> {
                  log.info("ToolUtils.runReviewPipeline: Critic 1 → start");
                  String result = critic1Agent.reviewBlocking(c1Key, safe);
                  log.info("ToolUtils.runReviewPipeline: Critic 1 → done ({}c)", result.length());
                  return result;
                })
            .exceptionally(
                ex -> {
                  log.warn("ToolUtils.runReviewPipeline: Critic 1 → failed: {}", ex.getMessage());
                  return "*(Critic 1 unavailable: " + ex.getMessage() + ")*";
                });

    CompletableFuture<String> c2 =
        CompletableFuture.supplyAsync(
                () -> {
                  log.info("ToolUtils.runReviewPipeline: Critic 2 → start");
                  String result = critic2Agent.reviewBlocking(c2Key, safe);
                  log.info("ToolUtils.runReviewPipeline: Critic 2 → done ({}c)", result.length());
                  return result;
                })
            .exceptionally(
                ex -> {
                  log.warn("ToolUtils.runReviewPipeline: Critic 2 → failed: {}", ex.getMessage());
                  return "*(Critic 2 unavailable: " + ex.getMessage() + ")*";
                });

    CompletableFuture.allOf(coderFuture, c1, c2).join();
    log.info("ToolUtils.runReviewPipeline: all 3 agents done — memoryKey={}", memoryKey);

    return """
                ### Coder — Improvement Suggestions

                %s

                ---

                ## Critic 1 — Correctness & Bug Review

                %s

                ---

                ## Critic 2 — Design Quality & Security Review

                %s
                """
        .formatted(coderFuture.join(), c1.join(), c2.join());
  }

  /**
   * Runs Critic1 and Critic2 concurrently and merges their reports. Uses the current thread's
   * {@link ProgressContext} for progress messages.
   *
   * @param memoryKey LangChain4j memory key
   * @param code source code to review (original, not coder output)
   * @return formatted report combining both critic reviews
   */
  public String parallelCriticReview(String memoryKey, String code) {
    return parallelCriticReview(memoryKey, code, ProgressContext.get());
  }

  /**
   * Runs Critic1 and Critic2 concurrently and merges their reports. Total latency is bounded by the
   * slower critic, not their sum. Called by {@link #runReviewPipeline} and by {@link
   * com.lantz.airouter.tools.GenerateWithPlanTool}.
   *
   * <p>The {@code progress} consumer is captured on the calling thread. The critic tasks run on
   * ForkJoin threads where the ThreadLocal ProgressContext is not set; passing the consumer
   * explicitly ensures progress messages reach the UI regardless of which thread executes.
   *
   * @param memoryKey LangChain4j memory key
   * @param code source code to review (original, not coder output)
   * @param progress progress sink captured on the calling thread
   * @return formatted report combining both critic reviews
   */
  public String parallelCriticReview(String memoryKey, String code, Consumer<String> progress) {
    String safe = escapeBraces(code);
    log.info(
        "ToolUtils.parallelCriticReview: starting — memoryKey={} codeLen={}",
        memoryKey,
        code.length());
    // Unique key suffixes prevent concurrent memory slot collisions; reviewBlocking() avoids
    // the streaming-callback cross-wiring bug present when multiple TokenStreams run together.
    String c1Key = memoryKey + ":c1";
    String c2Key = memoryKey + ":c2";
    CompletableFuture<String> c1 =
        CompletableFuture.supplyAsync(
                () -> {
                  log.info("ToolUtils.parallelCriticReview: Critic 1 → start");
                  String result = critic1Agent.reviewBlocking(c1Key, safe);
                  log.info(
                      "ToolUtils.parallelCriticReview: Critic 1 → done ({}c)", result.length());
                  return result;
                })
            .exceptionally(
                ex -> {
                  log.warn(
                      "ToolUtils.parallelCriticReview: Critic 1 → failed: {}", ex.getMessage());
                  return "*(Critic 1 unavailable: " + ex.getMessage() + ")*";
                });
    CompletableFuture<String> c2 =
        CompletableFuture.supplyAsync(
                () -> {
                  log.info("ToolUtils.parallelCriticReview: Critic 2 → start");
                  String result = critic2Agent.reviewBlocking(c2Key, safe);
                  log.info(
                      "ToolUtils.parallelCriticReview: Critic 2 → done ({}c)", result.length());
                  return result;
                })
            .exceptionally(
                ex -> {
                  log.warn(
                      "ToolUtils.parallelCriticReview: Critic 2 → failed: {}", ex.getMessage());
                  return "*(Critic 2 unavailable: " + ex.getMessage() + ")*";
                });

    log.info("ToolUtils.parallelCriticReview: waiting for both critics…");
    String r1 = c1.join();
    String r2 = c2.join();
    log.info("ToolUtils.parallelCriticReview: both critics done");

    return """
                ## Critic 1 — Correctness & Bug Review

                %s

                ---

                ## Critic 2 — Design Quality & Security Review

                %s
                """
        .formatted(r1, r2);
  }

  /**
   * Splits a list of source files into content strings that each stay within {@link
   * #MAX_CHUNK_CHARS}. Files are prefixed with a path comment. Files larger than {@code
   * MAX_CHUNK_CHARS} are split at line boundaries into multiple chunks.
   *
   * <p>Used by {@link com.lantz.airouter.tools.ReviewFileTool} and {@link
   * com.lantz.airouter.tools.ReviewDirectoryTool}.
   *
   * @param files ordered list of source files to chunk
   * @param root base path used to relativise file headers
   * @return list of content strings, each within the character limit
   */
  public List<String> buildChunks(List<Path> files, Path root) {
    List<String> chunks = new ArrayList<>();
    StringBuilder current = new StringBuilder();

    for (Path file : files) {
      String header = "// === " + root.relativize(file) + " ===\n";
      String content;
      try {
        content = Files.readString(file);
      } catch (IOException e) {
        log.warn(
            "ClusterTools.buildChunks: skipping unreadable file {} — {}", file, e.getMessage());
        continue;
      }
      String block = header + content + "\n\n";

      if (!current.isEmpty() && current.length() + block.length() > MAX_CHUNK_CHARS) {
        chunks.add(current.toString());
        current = new StringBuilder();
      }

      if (block.length() > MAX_CHUNK_CHARS) {
        if (!current.isEmpty()) {
          chunks.add(current.toString());
          current = new StringBuilder();
        }
        splitAtLines(block, MAX_CHUNK_CHARS, chunks);
      } else {
        current.append(block);
      }
    }

    if (!current.isEmpty()) {
      chunks.add(current.toString());
    }
    return chunks;
  }

  /**
   * Runs a fast lightweight analysis of the given code using the FastAgent. Uses the current
   * thread's {@link ProgressContext} for progress messages.
   *
   * @param code source code to analyse
   * @param memoryKey LangChain4j memory key
   * @param label optional label for the progress message (may be {@code null})
   * @return formatted analysis output
   */
  public String runAnalysisPipeline(String code, String memoryKey, String label) {
    return runAnalysisPipeline(code, memoryKey, label, ProgressContext.get());
  }

  /**
   * Runs a fast lightweight analysis of the given code using the FastAgent. Used for quick
   * single-pass analysis where the full Coder + Critics pipeline is not needed.
   *
   * @param code source code to analyse
   * @param memoryKey LangChain4j memory key
   * @param label optional label for the progress message (may be {@code null})
   * @param progress progress sink captured on the calling thread
   * @return formatted analysis output
   */
  public String runAnalysisPipeline(
      String code, String memoryKey, String label, Consumer<String> progress) {
    String msg = label != null ? "⏳ Analyzing " + label + "…" : "⏳ Analyzing code…";
    progress.accept(msg);
    String analysis =
        fastAgent.chat(
            memoryKey,
            "List the key bugs, code quality issues, and improvement opportunities in the "
                + "following code. Be concise — use short bullet points, no code rewrites:\n\n"
                + escapeBraces(code));
    return "### Analysis\n\n" + analysis;
  }

  // =========================================================================
  // Static utilities
  // =========================================================================

  /**
   * Collects a streaming {@link TokenStream} into a plain {@link String} by blocking the calling
   * thread until generation completes or fails.
   *
   * <p>Using a streaming model prevents HTTP read-timeout failures on slow nodes: tokens flow back
   * continuously, so the timeout clock never expires mid-generation. Ollama also detects a dropped
   * connection on the next token write and stops immediately, preventing duplicate inference runs
   * when the router retries.
   *
   * @param stream the token stream returned by a streaming {@code @AiService} method
   * @return the fully assembled response text
   * @throws RuntimeException if the stream errors or the waiting thread is interrupted
   */
  public static String collectStream(TokenStream stream) {
    StringBuilder sb = new StringBuilder();
    CountDownLatch latch = new CountDownLatch(1);
    AtomicReference<Throwable> err = new AtomicReference<>();
    stream
        .onPartialResponse(sb::append)
        .onCompleteResponse((ChatResponse r) -> latch.countDown())
        .onError(
            t -> {
              err.set(t);
              latch.countDown();
            })
        .start();
    try {
      latch.await();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new RuntimeException("Interrupted while collecting token stream", e);
    }
    if (err.get() != null) throw new RuntimeException(err.get());
    return sb.toString();
  }

  // ── Package-private helpers ───────────────────────────────────────────────

  // LangChain4j's template engine matches \{\{(.+?)\}\} (double-brace) as variable
  // placeholders. Inserting a space inside any {{ or }} breaks the two-char sequence
  // without altering how the model reads the code.
  static String escapeBraces(String s) {
    return s.replace("{{", "{ {").replace("}}", "} }");
  }

  private static void splitAtLines(String text, int maxChars, List<String> out) {
    int start = 0;
    while (start < text.length()) {
      if (start + maxChars >= text.length()) {
        out.add(text.substring(start));
        break;
      }
      int end = text.lastIndexOf('\n', start + maxChars);
      if (end <= start) end = start + maxChars;
      out.add(text.substring(start, end + 1));
      start = end + 1;
    }
  }
}
