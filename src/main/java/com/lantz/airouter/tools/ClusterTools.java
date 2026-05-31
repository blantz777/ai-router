package com.lantz.airouter.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lantz.airouter.agents.CoderAgent;
import com.lantz.airouter.agents.Critic1Agent;
import com.lantz.airouter.agents.Critic2Agent;
import com.lantz.airouter.agents.PlannerAgent;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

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
import java.util.stream.Collectors;

/**
 * LangChain4j @Tool methods wired into FastAgent and RagAgent (the only agents
 * whose underlying models — llama3.2:8b — support the Ollama tools API).
 *
 * When a user asks an agent to perform an action that maps to one of these methods,
 * the agent calls the tool automatically during inference and incorporates the
 * result into its reply. No explicit invocation syntax ("use the tool") is required.
 *
 * Wiring
 * ──────
 * FastAgent and RagAgent carry  tools = {"clusterTools"}  in their @AiService annotation.
 * PlannerAgent, CoderAgent, Critic1Agent, Critic2Agent do NOT — their models don't
 * support the Ollama tools API and would return HTTP 400 if tools were sent.
 *
 * Dependency graph (no cycles)
 * ────────────────────────────
 * FastAgent  ──tools──▶  ClusterTools  ──▶  PlannerAgent
 * RagAgent   ──tools──▶  ClusterTools  ──▶  CoderAgent
 *                                      ──▶  Critic1Agent
 *                                      ──▶  Critic2Agent
 *
 * RouterController injects all six agents but does not inject ClusterTools,
 * so there is no cycle through RouterController.
 *
 * Memory keys
 * ───────────
 * Tool invocations from the chat path have no externally supplied session ID.
 * A fresh UUID is generated per top-level tool call and shared by all sub-agent
 * calls within that invocation. This gives each tool call internal continuity
 * (Planner result feeds Coder, etc.) without polluting the calling agent's memory.
 *
 * Tools
 * ─────
 *   generateImage      — text-to-image via Ollama on M4 Mini; saves PNG to /tmp/
 *   deepCodeReview     — Coder suggestions + parallel Critic 1 & 2
 *   generateWithPlan   — Planner → Coder → parallel Critic 1 & 2
 *   reviewDirectory    — server-side walk, chunked by package, full pipeline per chunk
 */
@Component("clusterTools")
public class ClusterTools {

    private static final Logger log = LoggerFactory.getLogger(ClusterTools.class);

    /** Where generated images are saved. Created on first use. */
    private static final Path IMAGE_DIR = Path.of("/tmp/ai-router-images");

    /**
     * Maximum characters per review chunk sent to the sub-agent models.
     * 12 000 chars ≈ 3 000 tokens — fits inside the 4 096-token context
     * windows of mistral:7b and deepseek-coder:6.7b with room for the
     * system prompt and the response.
     */
    private static final int MAX_CHUNK_CHARS = 12_000;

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

    // ── Sub-agents used by the review / generation tools ─────────────────────
    private final PlannerAgent plannerAgent;
    private final CoderAgent   coderAgent;
    private final Critic1Agent critic1Agent;
    private final Critic2Agent critic2Agent;

    private final ObjectMapper mapper = new ObjectMapper();

    public ClusterTools(PlannerAgent plannerAgent,
                        CoderAgent   coderAgent,
                        Critic1Agent critic1Agent,
                        Critic2Agent critic2Agent) {
        this.plannerAgent = plannerAgent;
        this.coderAgent   = coderAgent;
        this.critic1Agent = critic1Agent;
        this.critic2Agent = critic2Agent;
    }

    // =========================================================================
    // Tool: generate_image
    // =========================================================================

    /**
     * Generates an image by calling Ollama's /api/generate directly (OllamaImageModel
     * is not available in langchain4j-ollama:1.0.0-beta1). The PNG is decoded from
     * the base64 "response" field and saved under /tmp/ai-router-images/.
     *
     * @param prompt Detailed description of the image to create.
     * @return Absolute path to the saved PNG file.
     */
    @Tool("Generate a visual image or picture from a text description using the local Ollama " +
          "image model on the M4 Mini. Saves the result as a PNG file and returns the file path. " +
          "ONLY use this when the user explicitly asks to create, draw, paint, or generate a " +
          "visual image or picture. Do NOT use for text questions, explanations, or code tasks.")
    public String generateImage(
            @P("Detailed description of the image — subject, style, mood, colours, " +
               "composition. The more specific, the better the result.")
            String prompt) {

        if (prompt == null || prompt.isBlank()) {
            throw new IllegalArgumentException("A non-empty image description is required.");
        }
        log.info("ClusterTools.generateImage: model='{}' prompt='{}'", imageModel, prompt);

        ObjectNode requestBody = mapper.createObjectNode();
        requestBody.put("model",  imageModel);
        requestBody.put("prompt", prompt);
        requestBody.put("stream", false);

        if (imageWidth > 0 || imageHeight > 0) {
            ObjectNode options = mapper.createObjectNode();
            if (imageWidth  > 0) options.put("width",  imageWidth);
            if (imageHeight > 0) options.put("height", imageHeight);
            requestBody.set("options", options);
        }

        long timeoutSecs = 300;
        if (imageTimeout != null && imageTimeout.endsWith("s")) {
            try { timeoutSecs = Long.parseLong(imageTimeout.substring(0, imageTimeout.length() - 1)); }
            catch (NumberFormatException ignored) {}
        }

        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(imageUrl + "/api/generate"))
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(timeoutSecs))
                    .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(requestBody)))
                    .build();

            HttpResponse<String> httpResponse = client.send(request, HttpResponse.BodyHandlers.ofString());

            if (httpResponse.statusCode() != 200) {
                throw new IllegalStateException(
                        "Ollama returned HTTP " + httpResponse.statusCode() + ": " + httpResponse.body());
            }

            JsonNode responseJson = mapper.readTree(httpResponse.body());
            String base64Data = responseJson.path("response").asText("").strip();

            if (base64Data.isEmpty()) {
                throw new IllegalStateException(
                        "Ollama returned no image data. Ensure '" + imageModel +
                        "' is an image-generation model: ollama pull " + imageModel);
            }

            // Strip optional data-URL prefix (e.g. "data:image/png;base64,...")
            if (base64Data.contains(",")) {
                base64Data = base64Data.substring(base64Data.indexOf(',') + 1);
            }

            Files.createDirectories(IMAGE_DIR);
            String filename = "generated_" + UUID.randomUUID() + ".png";
            Path outPath = IMAGE_DIR.resolve(filename);
            Files.write(outPath, Base64.getDecoder().decode(base64Data));

            log.info("ClusterTools.generateImage: saved {} bytes to {}",
                    outPath.toFile().length(), outPath);

            return "Image generated successfully.\n" +
                   "File:   " + outPath.toAbsolutePath() + "\n" +
                   "Model:  " + imageModel + "\n" +
                   "Prompt: " + prompt;

        } catch (IOException | InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Image generation failed: " + e.getMessage(), e);
        }
    }

    // =========================================================================
    // Tool: deep_code_review
    // =========================================================================

    /**
     * Runs the source code through the Coder agent for improvement suggestions,
     * then through both Critic agents in parallel.
     *
     * @param code Source code snippet or full file to review.
     * @return Structured report: Coder improvements + Critic 1 (correctness) +
     *         Critic 2 (design/security).
     */
    @Tool("Review SOURCE CODE using the full multi-agent pipeline: the Coder agent suggests " +
          "improvements to the provided code, then Critic 1 (correctness & bugs) and Critic 2 " +
          "(design & security) review it in parallel. Returns a structured report. " +
          "ONLY use this when the user explicitly provides source code (Java, Python, etc.) and " +
          "asks for a code review. Do NOT use for general questions, explanations, or planning. " +
          "For whole-directory reviews use reviewDirectory instead.")
    public String deepCodeReview(
            @P("The source code the user pasted in their message. " +
               "Must be actual code from the user's message. Never invent this value.")
            String code) {

        if (code == null || code.isBlank()) {
            throw new IllegalArgumentException("'code' is required.");
        }
        String memoryKey = "tool:review:" + UUID.randomUUID();
        log.info("ClusterTools.deepCodeReview: memoryKey={} codeLen={}", memoryKey, code.length());
        return runReviewPipeline(code, memoryKey);
    }

    // =========================================================================
    // Tool: generate_with_plan
    // =========================================================================

    /**
     * Full multi-agent code generation: Planner decomposes the description into a
     * numbered implementation plan, Coder implements it step by step, then both
     * Critics review the output in parallel.
     *
     * @param description Feature or task description to implement.
     * @return Plan, generated code, and both critic reviews.
     */
    @Tool("Generate SOFTWARE CODE for a described software feature using the full multi-agent " +
          "pipeline: Planner decomposes the software feature into an implementation plan, Coder " +
          "writes the code, then Critic 1 and Critic 2 review it in parallel. Returns plan + " +
          "code + reviews. ONLY use this when the user explicitly asks to implement, build, or " +
          "code a software feature or component. Do NOT use for general questions, weather, " +
          "history, explanations, research, or any non-software task.")
    public String generateWithPlan(
            @P("The software feature or component the user explicitly asked to implement. " +
               "Must come from the user's message. Never invent this value.")
            String description) {

        if (description == null || description.isBlank()) {
            throw new IllegalArgumentException("'description' is required.");
        }
        String memoryKey = "tool:plan:" + UUID.randomUUID();
        log.info("ClusterTools.generateWithPlan: memoryKey={}", memoryKey);

        String plan = plannerAgent.plan(memoryKey,
                "Break down this feature into a clear, numbered implementation plan:\n\n" + description);

        String code = coderAgent.code(memoryKey,
                "Implement the following plan step by step:\n\n" + plan
                + "\n\nOriginal requirement: " + description);

        String criticReport = parallelCriticReview(memoryKey, code);

        return """
                ## Plan

                %s

                ---

                ## Generated Code

                %s

                ---

                %s
                """.formatted(plan, code, criticReport);
    }

    // =========================================================================
    // Tool: review_directory
    // =========================================================================

    /**
     * Walks a directory on the router's local filesystem, collects all .java files,
     * groups them by package directory, splits large packages into sub-chunks, and
     * runs the full Coder + dual-Critic review pipeline on each chunk.
     *
     * @param path Absolute path to the directory to review.
     * @return One structured report section per package chunk.
     */
    @Tool("Review an entire Java SOURCE CODE project on the router's local filesystem by walking " +
          "a directory path. Groups .java files by package and runs the full Coder + dual-Critic " +
          "review pipeline on each package. Returns one report section per package. " +
          "ONLY use this when the user's message contains an explicit absolute filesystem path " +
          "AND asks to review the source code at that path. " +
          "Do NOT invent or guess a path. Do NOT use for general questions.")
    public String reviewDirectory(
            @P("The absolute filesystem path the user stated in their message. " +
               "Must start with /. Never invent or guess this value.")
            String path) {

        if (path == null || path.isBlank()) {
            throw new IllegalArgumentException("'path' is required.");
        }

        Path root = Path.of(path);
        if (!Files.isDirectory(root)) {
            throw new IllegalArgumentException("Not a directory: " + path);
        }

        List<Path> allFiles;
        try (var stream = Files.walk(root)) {
            allFiles = stream
                    .filter(Files::isRegularFile)                      // excludes dirs and root itself
                    .filter(p -> p.getFileName() != null               // root paths return null filename
                              && p.getFileName().toString().endsWith(".java"))
                    .sorted()
                    .collect(Collectors.toList());
        } catch (IOException e) {
            throw new RuntimeException("Failed to walk directory: " + e.getMessage(), e);
        }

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
                String heading = pkgChunks.size() > 1
                        ? "Package `" + pkgLabel + "` — part " + (ci + 1) + " of " + pkgChunks.size()
                        : "Package `" + pkgLabel + "`";
                chunks.add(new ReviewChunk(heading, pkgChunks.get(ci)));
            }
        }

        String baseMemoryKey = "tool:dir:" + UUID.randomUUID();
        log.info("ClusterTools.reviewDirectory: {} files, {} packages, {} chunks — path={}",
                allFiles.size(), byPackage.size(), chunks.size(), path);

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

        for (int i = 0; i < chunks.size(); i++) {
            ReviewChunk chunk = chunks.get(i);
            log.info("ClusterTools.reviewDirectory: chunk {}/{} — {}", i + 1, chunks.size(), chunk.heading());
            String chunkMemoryKey = baseMemoryKey + ":chunk:" + (i + 1);
            String review = runReviewPipeline(chunk.code(), chunkMemoryKey);
            report.append("---\n\n");
            report.append("## ").append(chunk.heading()).append("\n\n");
            report.append(review).append("\n\n");
        }

        return report.toString();
    }

    // =========================================================================
    // Private helpers
    // =========================================================================

    /**
     * Runs the standard Coder → parallel-Critics pipeline.
     * Used by deepCodeReview (single snippet) and reviewDirectory (one call per chunk).
     */
    private String runReviewPipeline(String code, String memoryKey) {
        String improved = coderAgent.code(memoryKey,
                "Review the following code and suggest concrete improvements:\n\n" + code);

        String criticReport = parallelCriticReview(memoryKey,
                "Original code:\n\n" + code + "\n\nImproved version:\n\n" + improved);

        return """
                ### Coder — Improvement Suggestions

                %s

                ---

                %s
                """.formatted(improved, criticReport);
    }

    /**
     * Runs Critic1 and Critic2 concurrently and merges their reports.
     * Total latency is bounded by the slower critic, not their sum.
     */
    private String parallelCriticReview(String memoryKey, String code) {
        CompletableFuture<String> c1 = CompletableFuture.supplyAsync(
                () -> critic1Agent.review(memoryKey, code));
        CompletableFuture<String> c2 = CompletableFuture.supplyAsync(
                () -> critic2Agent.review(memoryKey, code));

        return """
                ## Critic 1 — Correctness & Bug Review

                %s

                ---

                ## Critic 2 — Design Quality & Security Review

                %s
                """.formatted(c1.join(), c2.join());
    }

    /**
     * Splits a list of source files into content strings that each stay within
     * MAX_CHUNK_CHARS. Files are prefixed with a path comment. A file larger than
     * MAX_CHUNK_CHARS is sent as its own chunk rather than being skipped.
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
                log.warn("ClusterTools.buildChunks: skipping unreadable file {} — {}", file, e.getMessage());
                continue;
            }
            String block = header + content + "\n\n";

            if (!current.isEmpty() && current.length() + block.length() > MAX_CHUNK_CHARS) {
                chunks.add(current.toString());
                current = new StringBuilder();
            }
            current.append(block);
        }

        if (!current.isEmpty()) {
            chunks.add(current.toString());
        }
        return chunks;
    }
}
