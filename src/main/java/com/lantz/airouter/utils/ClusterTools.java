package com.lantz.airouter.utils;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lantz.airouter.agents.CoderAgent;
import com.lantz.airouter.agents.Critic1Agent;
import com.lantz.airouter.agents.Critic2Agent;
import com.lantz.airouter.agents.FastAgent;
import com.lantz.airouter.agents.PlannerAgent;
import com.lantz.protocol.interfaces.ProgressContext;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.service.TokenStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * LangChain4j @Tool methods wired into FastAgent and RagAgent (the only agents whose underlying
 * models — llama3.2:8b — support the Ollama tools API).
 *
 * <p>When a user asks an agent to perform an action that maps to one of these methods, the agent
 * calls the tool automatically during inference and incorporates the result into its reply. No
 * explicit invocation syntax ("use the tool") is required.
 *
 * <p>Wiring ────── FastAgent and RagAgent carry tools = {"clusterTools"} in their @AiService
 * annotation. PlannerAgent, CoderAgent, Critic1Agent, Critic2Agent do NOT — their models don't
 * support the Ollama tools API and would return HTTP 400 if tools were sent.
 *
 * <p>Dependency graph (no cycles) ──────────────────────────── FastAgent ──tools──▶ ClusterTools
 * ──▶ PlannerAgent RagAgent ──tools──▶ ClusterTools ──▶ CoderAgent ──▶ Critic1Agent ──▶
 * Critic2Agent
 *
 * <p>RouterController injects all six agents but does not inject ClusterTools, so there is no cycle
 * through RouterController.
 *
 * <p>Memory keys ─────────── Tool invocations from the chat path have no externally supplied
 * session ID. A fresh UUID is generated per top-level tool call and shared by all sub-agent calls
 * within that invocation. This gives each tool call internal continuity (Planner result feeds
 * Coder, etc.) without polluting the calling agent's memory.
 *
 * <p>Tools ───── generateImage — text-to-image via Ollama on M4 Mini; saves PNG to /tmp/
 * deepCodeReview — Coder suggestions + parallel Critic 1 &amp; 2 generateWithPlan — Planner &rarr;
 * Coder &rarr; parallel Critic 1 &amp; 2 reviewDirectory — server-side walk, chunked by package,
 * full pipeline per chunk
 */
@Component("clusterTools")
public class ClusterTools {

  private static final Logger log = LoggerFactory.getLogger(ClusterTools.class);

  /** Where generated images are saved. Created on first use. */
  private static final Path IMAGE_DIR = Path.of("/tmp/ai-router-images");

  /**
   * Deduplicates concurrent image generation requests with the same prompt. Claude Code sends
   * parallel requests; both hit isImageRequest() and would both generate an image. The second
   * caller waits for the first to finish and receives the same result rather than generating a
   * duplicate. Keys are normalized prompts; values are in-progress CompletableFutures.
   */
  private final java.util.concurrent.ConcurrentHashMap<
          String, java.util.concurrent.CompletableFuture<String>>
      inProgressImages = new java.util.concurrent.ConcurrentHashMap<>();

  /**
   * Maximum characters per review chunk sent to the sub-agent models. 12 000 chars ≈ 3 000 tokens —
   * fits inside the 4 096-token context windows of mistral:7b and deepseek-coder:6.7b with room for
   * the system prompt and the response.
   */
  private static final int MAX_CHUNK_CHARS = 4_000;

  // ── Image generation config ───────────────────────────────────────────────
  @Value("${cluster.image.url}")
  private String imageUrl;

  @Value("${cluster.image.model}")
  private String imageModel;

  @Value("${cluster.image.width:0}")
  private int imageWidth;

  @Value("${cluster.image.height:0}")
  private int imageHeight;

  @Value("${cluster.image.timeout}")
  private String imageTimeout;

  @Value("${router.base-url:http://10.0.1.251:8080}")
  private String routerBaseUrl;

  // ── Fast model (used for prompt enhancement) ──────────────────────────────
  @Value("${langchain4j.ollama.chat-model.base-url}")
  private String fastModelUrl;

  @Value("${langchain4j.ollama.chat-model.model-name}")
  private String fastModelName;

  @Value("${cluster.image.enhance-prompt:true}")
  private boolean enhancePrompt;

  /**
   * System prompt for the Subject-Context-Style image prompt enhancement. Distilled from the SCS
   * framework (https://github.com/shinpr/mcp-image).
   */
  private static final String IMAGE_ENHANCE_SYSTEM =
      """
            You are an expert image prompt engineer. Rewrite the given prompt using the \
            Subject-Context-Style framework:

              SUBJECT — physical characteristics, actions, poses, expressions, \
            distinctive features
              CONTEXT — setting, background, spatial relationships, time of day, \
            weather, atmosphere, mood
              STYLE   — artistic or photographic approach, artist references, \
            camera details, focal length, aperture, lighting angle

            Rules:
            - Preserve the user's intent exactly. Only add unspecified visual details.
            - Positive descriptions only — describe what IS present, never what to exclude.
            - Be specific: "golden hour sunlight at 15° angle" not "nice lighting".
            - Return a single flowing paragraph. No bullet points, no preamble, \
            no explanation — just the enhanced prompt.
            - If the original prompt is already highly detailed, return it unchanged.
            """;

  // ── Sub-agents used by the review / generation tools ─────────────────────
  private final PlannerAgent plannerAgent;
  private final CoderAgent coderAgent;
  private final Critic1Agent critic1Agent;
  private final Critic2Agent critic2Agent;
  private final FastAgent fastAgent;

  private final ObjectMapper mapper = new ObjectMapper();

  /**
   * Creates a {@code ClusterTools} with the agents required for the review and generation
   * pipelines.
   *
   * @param plannerAgent used for plan-guided code generation
   * @param coderAgent used for code generation and deep review
   * @param critic1Agent correctness reviewer
   * @param critic2Agent design/security reviewer
   * @param fastAgent fast 7b model used for lightweight directory analysis
   */
  public ClusterTools(
      PlannerAgent plannerAgent,
      CoderAgent coderAgent,
      Critic1Agent critic1Agent,
      Critic2Agent critic2Agent,
      FastAgent fastAgent) {
    this.plannerAgent = plannerAgent;
    this.coderAgent = coderAgent;
    this.critic1Agent = critic1Agent;
    this.critic2Agent = critic2Agent;
    this.fastAgent = fastAgent;
  }

  // =========================================================================
  // Pipeline: generate_image  (MCP only — NOT a @Tool)
  // =========================================================================
  // Not annotated with @Tool: small models (llama3.2:3b / :8b) cannot reliably
  // decide when NOT to call this tool. Any query mentioning a place, season, or
  // visual concept triggers it — even weather questions. Tool selection requires
  // stronger reasoning than these models provide.
  // Accessible via MCP: "Use generate_image to draw ..." in Claude Code.

  /**
   * Generates an image by calling Ollama's /api/generate directly (OllamaImageModel is not
   * available in langchain4j-ollama:1.0.0-beta1). The PNG is decoded from the base64 "response"
   * field and saved under /tmp/ai-router-images/.
   *
   * @param prompt Detailed description of the image to create.
   * @return Absolute path to the saved PNG file.
   */
  public String generateImage(String prompt) {

    if (prompt == null || prompt.isBlank()) {
      throw new IllegalArgumentException("A non-empty image description is required.");
    }

    // Deduplicate: if a generation for the same prompt is already in progress
    // (Claude Code sends parallel requests), wait for the first and return its result.
    String key = prompt.toLowerCase().strip();
    java.util.concurrent.CompletableFuture<String> existing = inProgressImages.get(key);
    if (existing != null) {
      log.info(
          "ClusterTools.generateImage: duplicate request for '{}' — waiting for in-progress result",
          prompt);
      try {
        return existing.get();
      } catch (Exception e) {
        throw new RuntimeException("Image generation failed: " + e.getMessage(), e);
      }
    }

    java.util.concurrent.CompletableFuture<String> future =
        new java.util.concurrent.CompletableFuture<>();
    inProgressImages.put(key, future);

    // Optionally enhance the prompt with the Subject-Context-Style framework.
    // Controlled by cluster.image.enhance-prompt (default: true).
    String enhancedPrompt;
    if (enhancePrompt) {
      log.info("ClusterTools.generateImage: enhancing prompt — original='{}'", prompt);
      enhancedPrompt = enhanceImagePrompt(prompt);
      log.info("ClusterTools.generateImage: enhanced prompt — result='{}'", enhancedPrompt);
      log.info(
          "ClusterTools.generateImage: sending to model='{}' ({})",
          imageModel,
          enhancedPrompt.equals(prompt) ? "unchanged" : "enhanced");
    } else {
      log.info(
          "ClusterTools.generateImage: model='{}' prompt='{}' (enhancement disabled)",
          imageModel,
          prompt);
      enhancedPrompt = prompt;
    }

    ObjectNode requestBody = mapper.createObjectNode();
    requestBody.put("model", imageModel);
    requestBody.put("prompt", enhancedPrompt);
    requestBody.put("stream", false);

    if (imageWidth > 0 || imageHeight > 0) {
      ObjectNode options = mapper.createObjectNode();
      if (imageWidth > 0) options.put("width", imageWidth);
      if (imageHeight > 0) options.put("height", imageHeight);
      requestBody.set("options", options);
    }

    long timeoutSecs = 300;
    if (imageTimeout != null && imageTimeout.endsWith("s")) {
      try {
        timeoutSecs = Long.parseLong(imageTimeout.substring(0, imageTimeout.length() - 1));
      } catch (NumberFormatException ignored) {
      }
    }

    HttpClient client =
        HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .version(java.net.http.HttpClient.Version.HTTP_1_1)
            .build();
    try {
      String requestJson = mapper.writeValueAsString(requestBody);
      HttpRequest request =
          HttpRequest.newBuilder()
              .uri(URI.create(imageUrl + "/api/generate"))
              .header("Content-Type", "application/json; charset=utf-8")
              .timeout(Duration.ofSeconds(timeoutSecs))
              .POST(
                  HttpRequest.BodyPublishers.ofString(
                      requestJson, java.nio.charset.StandardCharsets.UTF_8))
              .build();

      HttpResponse<String> httpResponse =
          client.send(request, HttpResponse.BodyHandlers.ofString());

      if (httpResponse.statusCode() != 200) {
        throw new IllegalStateException(
            "Ollama returned HTTP " + httpResponse.statusCode() + ": " + httpResponse.body());
      }

      JsonNode responseJson = mapper.readTree(httpResponse.body());

      // Image-generation models return base64 data in the "image" field.
      // Text-completion models use "response". Check "image" first.
      String base64Data = responseJson.path("image").asText("").strip();
      if (base64Data.isEmpty()) {
        base64Data = responseJson.path("response").asText("").strip();
      }

      if (base64Data.isEmpty()) {
        throw new IllegalStateException(
            "Ollama returned no image data in the 'image' or 'response' field. Ensure '"
                + imageModel
                + "' is an image-generation model: ollama pull "
                + imageModel);
      }

      // Strip optional data-URL prefix (e.g. "data:image/png;base64,...")
      if (base64Data.contains(",")) {
        base64Data = base64Data.substring(base64Data.indexOf(',') + 1);
      }

      Files.createDirectories(IMAGE_DIR);
      String filename = "generated_" + UUID.randomUUID() + ".png";
      Path outPath = IMAGE_DIR.resolve(filename);
      Files.write(outPath, Base64.getDecoder().decode(base64Data));

      String imageUrl2 = routerBaseUrl.stripTrailing() + "/images/" + filename;
      log.info(
          "ClusterTools.generateImage: saved {} bytes → {}", outPath.toFile().length(), imageUrl2);

      String result =
          "Image generated successfully.\n"
              + "URL:    "
              + imageUrl2
              + "\n"
              + "Model:  "
              + imageModel
              + "\n"
              + "Prompt: "
              + enhancedPrompt
              + (enhancedPrompt.equals(prompt) ? "" : "\nOriginal prompt: " + prompt);

      future.complete(result);
      inProgressImages.remove(key);
      return result;

    } catch (IOException | InterruptedException e) {
      Thread.currentThread().interrupt();
      RuntimeException ex = new RuntimeException("Image generation failed: " + e.getMessage(), e);
      future.completeExceptionally(ex);
      inProgressImages.remove(key);
      throw ex;
    }
  }

  // =========================================================================
  // Pipeline: deep_code_review  (MCP only — NOT a @Tool)
  // =========================================================================
  // Not annotated with @Tool: llama3.2:8b lacks the judgment to reliably
  // decide when to call code-pipeline tools and hallucinates arguments
  // (paths, code) when none are present in the user's message.
  // These methods are called directly by McpController, where Claude Code
  // provides all required inputs explicitly before the call is dispatched.

  /**
   * Runs the source code through the Coder agent for improvement suggestions, then through both
   * Critic agents in parallel.
   *
   * @param code Source code snippet or full file to review.
   * @return Structured report: Coder improvements + Critic 1 (correctness) + Critic 2
   *     (design/security).
   */
  public String deepCodeReview(String code) {

    if (code == null || code.isBlank()) {
      throw new IllegalArgumentException("'code' is required.");
    }
    String memoryKey = "tool:review:" + UUID.randomUUID();
    log.info("ClusterTools.deepCodeReview: memoryKey={} codeLen={}", memoryKey, code.length());
    ProgressContext.get().accept("⏳ Starting deep code review…");
    return runReviewPipeline(code, memoryKey);
  }

  // =========================================================================
  // Pipeline: generate_with_plan  (MCP only — NOT a @Tool)
  // =========================================================================

  /**
   * Full multi-agent code generation: Planner decomposes the description into a numbered
   * implementation plan, Coder implements it step by step, then both Critics review the output in
   * parallel.
   *
   * @param description Feature or task description to implement.
   * @return Plan, generated code, and both critic reviews.
   */
  public String generateWithPlan(String description) {

    if (description == null || description.isBlank()) {
      throw new IllegalArgumentException("'description' is required.");
    }
    String memoryKey = "tool:plan:" + UUID.randomUUID();
    log.info("ClusterTools.generateWithPlan: memoryKey={}", memoryKey);
    Consumer<String> progress = ProgressContext.get();

    progress.accept("⏳ Planning implementation…");
    String plan =
        plannerAgent.plan(
            memoryKey,
            "Break down this feature into a clear, numbered implementation plan:\n\n"
                + description);

    progress.accept("⏳ Generating code from plan…");
    String code =
        collectStream(
            coderAgent.code(
                memoryKey,
                "Implement the following plan step by step:\n\n"
                    + plan
                    + "\n\nOriginal requirement: "
                    + description));

    progress.accept("⏳ Critics reviewing in parallel…");
    String criticReport = parallelCriticReview(memoryKey, code);

    return """
                ## Plan

                %s

                ---

                ## Generated Code

                %s

                ---

                %s
                """
        .formatted(plan, code, criticReport);
  }

  // =========================================================================
  // Pipeline: review_directory  (MCP only — NOT a @Tool)
  // =========================================================================

  /**
   * Walks a directory on the router's local filesystem, collects all .java files, groups them by
   * package directory, splits large packages into sub-chunks, and runs the full Coder + dual-Critic
   * review pipeline on each chunk.
   *
   * @param path Absolute path to the directory to review.
   * @return One structured report section per package chunk.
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
                  "reviewDirectory: skipping inaccessible path {} — {}", file, exc.getMessage());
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

    // Group by parent directory — each directory is one Java package
    Map<Path, List<Path>> byPackage = new LinkedHashMap<>();
    for (Path file : allFiles) {
      byPackage.computeIfAbsent(file.getParent(), k -> new ArrayList<>()).add(file);
    }

    // Pre-compute chunks so we know the total count before processing begins
    record ReviewChunk(String heading, String code) {}
    List<ReviewChunk> chunks = new ArrayList<>();
    for (Map.Entry<Path, List<Path>> entry : byPackage.entrySet()) {
      String pkgLabel = root.relativize(entry.getKey()).toString();
      if (pkgLabel.isEmpty()) pkgLabel = "(root)";
      List<String> pkgChunks = buildChunks(entry.getValue(), root);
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
        "ClusterTools.reviewDirectory: {} files, {} packages, {} chunks — path={}",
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

    Consumer<String> progress = ProgressContext.get();
    for (int i = 0; i < chunks.size(); i++) {
      ReviewChunk chunk = chunks.get(i);
      log.info(
          "ClusterTools.reviewDirectory: chunk {}/{} — {}", i + 1, chunks.size(), chunk.heading());
      progress.accept(
          "⏳ Reviewing chunk " + (i + 1) + " of " + chunks.size() + ": " + chunk.heading() + "…");
      String chunkMemoryKey = baseMemoryKey + ":chunk:" + (i + 1);
      String review = runReviewPipeline(chunk.code(), chunkMemoryKey);
      report.append("---\n\n");
      report.append("## ").append(chunk.heading()).append("\n\n");
      report.append(review).append("\n\n");
    }

    return report.toString();
  }

  // =========================================================================
  // Pipeline: review_file  (MCP only — NOT a @Tool)
  // =========================================================================

  /**
   * Reads a single source file on the router's local filesystem, splits it into chunks if needed,
   * and runs the full Coder + dual-Critic review pipeline on each.
   *
   * @param path Absolute path to the file to review.
   * @return Structured review report with coder suggestions and critic findings.
   */
  public String reviewFile(String path) {
    if (path == null || path.isBlank()) throw new IllegalArgumentException("'path' is required.");

    Path file = Path.of(path);
    if (!Files.isRegularFile(file)) throw new IllegalArgumentException("Not a file: " + path);

    Consumer<String> progress = ProgressContext.get();
    progress.accept("⏳ Reading " + file.getFileName() + "…");

    String content;
    try {
      content = Files.readString(file);
    } catch (IOException e) {
      throw new RuntimeException("Cannot read file: " + e.getMessage(), e);
    }

    List<String> chunks =
        buildChunks(List.of(file), file.getParent() != null ? file.getParent() : file);

    StringBuilder report = new StringBuilder();
    report.append("# File Review\n\n");
    report.append("**File:** `").append(path).append("`  \n");
    report.append("**Size:** ").append(content.length()).append(" chars");
    report.append("  |  **Chunks:** ").append(chunks.size()).append("\n\n");

    String baseMemoryKey = "tool:file:" + UUID.randomUUID();
    for (int i = 0; i < chunks.size(); i++) {
      String heading =
          chunks.size() > 1
              ? "`" + file.getFileName() + "` — part " + (i + 1) + " of " + chunks.size()
              : "`" + file.getFileName() + "`";
      log.info(
          "ClusterTools.reviewFile: chunk {}/{} — {} ({})",
          i + 1,
          chunks.size(),
          path,
          chunks.get(i).length());
      if (chunks.size() > 1) {
        progress.accept("⏳ Reviewing part " + (i + 1) + " of " + chunks.size() + "…");
      }
      String review = runReviewPipeline(chunks.get(i), baseMemoryKey + ":chunk:" + (i + 1));
      report.append("---\n\n## ").append(heading).append("\n\n").append(review).append("\n\n");
    }

    return report.toString();
  }

  // =========================================================================
  // Private helpers
  // =========================================================================

  /**
   * Enhances a bare image prompt using the Subject-Context-Style framework.
   *
   * <p>Calls qwen2.5:7b (fastModel) synchronously with the SCS system prompt. Takes 1–3 s on the M4
   * Mini — negligible against Flux's 60–90 s generation time. Returns the original prompt unchanged
   * on any failure, so image generation always proceeds.
   *
   * @param rawPrompt the user's original image description
   * @return an enriched single-paragraph prompt, or {@code rawPrompt} on failure
   */
  private String enhanceImagePrompt(String rawPrompt) {
    try {
      ObjectNode sysMsg =
          mapper.createObjectNode().put("role", "system").put("content", IMAGE_ENHANCE_SYSTEM);
      ObjectNode userMsg = mapper.createObjectNode().put("role", "user").put("content", rawPrompt);
      ObjectNode body = mapper.createObjectNode();
      body.put("model", fastModelName);
      body.set("messages", mapper.createArrayNode().add(sysMsg).add(userMsg));
      body.put("stream", false);
      body.putObject("options").put("num_ctx", 2048).put("num_predict", 256);

      HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
      HttpRequest request =
          HttpRequest.newBuilder()
              .uri(URI.create(fastModelUrl + "/api/chat"))
              .header("Content-Type", "application/json")
              .timeout(Duration.ofSeconds(30))
              .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)))
              .build();

      HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
      if (response.statusCode() != 200) {
        log.warn(
            "ClusterTools.enhanceImagePrompt: Ollama returned {} — using original",
            response.statusCode());
        return rawPrompt;
      }

      String enhanced =
          mapper.readTree(response.body()).path("message").path("content").asText("").strip();
      return enhanced.isEmpty() ? rawPrompt : enhanced;

    } catch (Exception e) {
      log.warn("ClusterTools.enhanceImagePrompt: failed ({}) — using original", e.getMessage());
      return rawPrompt;
    }
  }

  /**
   * Runs the standard Coder → parallel-Critics pipeline. Used by deepCodeReview (single snippet)
   * and reviewDirectory (one call per chunk).
   */
  private String runReviewPipeline(String code, String memoryKey) {
    Consumer<String> progress = ProgressContext.get();

    progress.accept("⏳ Coder reviewing code…");
    log.info(
        "ClusterTools.runReviewPipeline: coder start — memoryKey={} codeLen={}",
        memoryKey,
        code.length());
    String improved =
        collectStream(
            coderAgent.code(
                memoryKey,
                "Review the following code. List concrete improvement suggestions as short bullet"
                    + " points — do NOT rewrite the code, only list issues and suggestions:\n\n"
                    + escapeBraces(code)));
    log.info("ClusterTools.runReviewPipeline: coder done — outputLen={}", improved.length());

    progress.accept("⏳ Critics reviewing in parallel…");
    String criticReport = parallelCriticReview(memoryKey, code);

    return """
                ### Coder — Improvement Suggestions

                %s

                ---

                %s
                """
        .formatted(improved, criticReport);
  }

  private String runAnalysisPipeline(String code, String memoryKey, String label) {
    String msg = label != null ? "⏳ Analyzing " + label + "…" : "⏳ Analyzing code…";
    ProgressContext.get().accept(msg);
    String analysis =
        fastAgent.chat(
            memoryKey,
            "List the key bugs, code quality issues, and improvement opportunities in the "
                + "following code. Be concise — use short bullet points, no code rewrites:\n\n"
                + escapeBraces(code));
    return "### Analysis\n\n" + analysis;
  }

  /**
   * Runs Critic1 and Critic2 concurrently and merges their reports. Total latency is bounded by the
   * slower critic, not their sum.
   */
  private String parallelCriticReview(String memoryKey, String code) {
    String safe = escapeBraces(code);
    log.info(
        "ClusterTools.parallelCriticReview: starting — memoryKey={} codeLen={}",
        memoryKey,
        code.length());
    CompletableFuture<String> c1 =
        CompletableFuture.supplyAsync(
                () -> {
                  log.info("ClusterTools.parallelCriticReview: Critic 1 → start");
                  String result = collectStream(critic1Agent.review(memoryKey, safe));
                  log.info(
                      "ClusterTools.parallelCriticReview: Critic 1 → done ({}c)", result.length());
                  return result;
                })
            .exceptionally(
                ex -> {
                  log.warn(
                      "ClusterTools.parallelCriticReview: Critic 1 → failed: {}", ex.getMessage());
                  return "*(Critic 1 unavailable: " + ex.getMessage() + ")*";
                });
    CompletableFuture<String> c2 =
        CompletableFuture.supplyAsync(
                () -> {
                  log.info("ClusterTools.parallelCriticReview: Critic 2 → start");
                  String result = collectStream(critic2Agent.review(memoryKey, safe));
                  log.info(
                      "ClusterTools.parallelCriticReview: Critic 2 → done ({}c)", result.length());
                  return result;
                })
            .exceptionally(
                ex -> {
                  log.warn(
                      "ClusterTools.parallelCriticReview: Critic 2 → failed: {}", ex.getMessage());
                  return "*(Critic 2 unavailable: " + ex.getMessage() + ")*";
                });

    log.info("ClusterTools.parallelCriticReview: waiting for both critics…");
    String r1 = c1.join();
    String r2 = c2.join();
    log.info("ClusterTools.parallelCriticReview: both critics done");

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
   * Splits a list of source files into content strings that each stay within MAX_CHUNK_CHARS. Files
   * are prefixed with a path comment. Files larger than MAX_CHUNK_CHARS are split at line
   * boundaries into multiple chunks.
   */
  private List<String> buildChunks(List<Path> files, Path root) {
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
        // File exceeds limit — flush current accumulator then split at line boundaries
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

  private static void splitAtLines(String text, int maxChars, List<String> out) {
    int start = 0;
    while (start < text.length()) {
      if (start + maxChars >= text.length()) {
        out.add(text.substring(start));
        break;
      }
      int end = text.lastIndexOf('\n', start + maxChars);
      if (end <= start) end = start + maxChars; // no newline in range, hard split
      out.add(text.substring(start, end + 1));
      start = end + 1;
    }
  }

  // LangChain4j's template engine matches \{\{(.+?)\}\} (double-brace) as variable
  // placeholders. Inserting a space inside any {{ or }} breaks the two-char sequence
  // without altering how the model reads the code.
  private static String escapeBraces(String s) {
    return s.replace("{{", "{ {").replace("}}", "} }");
  }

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
}
