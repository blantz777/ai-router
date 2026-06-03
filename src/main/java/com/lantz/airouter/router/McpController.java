package com.lantz.airouter.router;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lantz.airouter.agents.CoderAgent;
import com.lantz.airouter.agents.PlannerAgent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * MCP (Model Context Protocol) server — Streamable HTTP transport.
 *
 * All JSON-RPC 2.0 messages arrive at POST /mcp.
 * GET /mcp returns 405; the optional SSE subsidiary channel is not implemented,
 * so clients fall back to pure request/response mode.
 *
 * JSON-RPC methods handled
 * ────────────────────────
 *   initialize              — protocol handshake; returns capabilities + Mcp-Session-Id
 *   notifications/*         — client notifications (no "id" → 202 No Content)
 *   ping                    — liveness check
 *   tools/list              — enumerate available tools with inputSchema
 *   tools/call              — invoke a named tool
 *
 * Tools
 * ─────
 *   deep_code_review    — Coder suggestions + parallel Critic 1 & 2 on a code snippet
 *   generate_with_plan  — Planner → Coder → parallel Critic 1 & 2
 *   review_directory    — Walk a directory server-side, chunk by package, run the full
 *                         review pipeline on each chunk, return a structured report
 *
 * Claude Code settings.json
 * ─────────────────────────
 *   "mcpServers": {
 *     "private-cluster": { "url": "http://10.0.1.251:8080/mcp" }
 *   }
 */
@RestController
@RequestMapping("/mcp")
public class McpController {

    private static final Logger log = LoggerFactory.getLogger(McpController.class);

    private static final String PROTOCOL_VERSION = "2024-11-05";

    /**
     * Maximum characters per review chunk sent to the Ollama models.
     * 12 000 chars ≈ 3 000 tokens — fits comfortably inside the 4 096-token
     * context windows of mistral:7b and deepseek-coder:6.7b with room for the
     * system prompt and the response.  Packages whose combined source exceeds
     * this limit are automatically split into sequential sub-chunks.
     */
    private static final int MAX_CHUNK_CHARS = 12_000;

    // ── Image generation config (injected from cluster.image.* properties) ────
    // OllamaImageModel doesn't exist in langchain4j-ollama:1.0.0-beta1, so image
    // generation is implemented via a direct call to Ollama's /api/generate endpoint
    // using java.net.http.HttpClient (no extra dependency required).
    @Value("${cluster.image.url}")
    private String imageUrl;
    @Value("${cluster.image.model}")
    private String imageModelName;
    @Value("${cluster.image.width:0}")
    private int imageWidth;
    @Value("${cluster.image.height:0}")
    private int imageHeight;
    @Value("${cluster.image.timeout}")
    private String imageTimeout;

    private final PlannerAgent plannerAgent;
    private final CoderAgent coderAgent;
    private final RouterController routerController;
    private final ObjectMapper mapper = new ObjectMapper();

    public McpController(PlannerAgent plannerAgent,
                         CoderAgent coderAgent,
                         RouterController routerController) {
        this.plannerAgent = plannerAgent;
        this.coderAgent = coderAgent;
        this.routerController = routerController;
    }

    // ── Streamable HTTP entry points ──────────────────────────────────────────

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE,
                 produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ObjectNode> handleJsonRpc(
            @RequestBody JsonNode body,
            @RequestHeader(value = "Mcp-Session-Id", required = false) String sessionId) {

        String method   = body.path("method").asText("");
        JsonNode idNode = body.path("id");

        log.debug("MCP {} id={} session={}", method, idNode, sessionId);

        // Notifications have no "id" — 202 No Content, no body.
        if (idNode.isMissingNode() || idNode.isNull()) {
            return ResponseEntity.accepted().<ObjectNode>build();
        }

        return switch (method) {
            case "initialize" -> handleInitialize(idNode, body);
            case "ping"       -> success(idNode, mapper.createObjectNode());
            case "tools/list" -> handleToolsList(idNode);
            case "tools/call" -> handleToolsCall(idNode, body, sessionId);
            default           -> jsonRpcError(idNode, -32601, "Method not found: " + method);
        };
    }

    /** GET /mcp — 405 signals "no SSE channel"; client uses request/response only. */
    @GetMapping
    public ResponseEntity<Void> noSseChannel() {
        return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED).build();
    }

    // ── JSON-RPC method handlers ──────────────────────────────────────────────

    private ResponseEntity<ObjectNode> handleInitialize(JsonNode id, JsonNode body) {
        String clientVersion = body.path("params").path("protocolVersion").asText(PROTOCOL_VERSION);
        String clientName    = body.path("params").path("clientInfo").path("name").asText("unknown");
        log.info("MCP initialize — client='{}' protocolVersion='{}'", clientName, clientVersion);

        ObjectNode capabilities = mapper.createObjectNode();
        capabilities.set("tools", mapper.createObjectNode());

        ObjectNode serverInfo = mapper.createObjectNode();
        serverInfo.put("name", "private-cluster");
        serverInfo.put("version", "1.0.0");

        ObjectNode result = mapper.createObjectNode();
        result.put("protocolVersion", PROTOCOL_VERSION);
        result.set("capabilities", capabilities);
        result.set("serverInfo", serverInfo);

        HttpHeaders headers = new HttpHeaders();
        headers.set("Mcp-Session-Id", UUID.randomUUID().toString());

        return ResponseEntity.ok().headers(headers).body(jsonRpcResult(id, result));
    }

    private ResponseEntity<ObjectNode> handleToolsList(JsonNode id) {
        ArrayNode tools = mapper.createArrayNode();

        tools.add(toolDef(
                "deep_code_review",
                "Use this tool whenever the user asks you to review, critique, analyse, or " +
                "check source code for quality, bugs, or improvements. " +
                "Passes the code through a Coder agent for improvement suggestions, then " +
                "through two Critic agents in parallel (Critic 1: correctness and bugs; " +
                "Critic 2: design quality and security). " +
                "Returns a structured multi-part report. " +
                "For reviewing an entire project directory use review_directory instead.",
                "code",
                "The complete source code to review — paste the full file or the relevant snippet."
        ));

        tools.add(toolDef(
                "generate_with_plan",
                "Use this tool whenever the user asks you to implement, build, or create a " +
                "software feature, component, or system. " +
                "Runs a full multi-agent pipeline: Planner decomposes the requirement into a " +
                "numbered implementation plan, Coder implements each step, then both Critics " +
                "review the result in parallel. " +
                "Returns the plan, the generated code, and both review reports.",
                "description",
                "The software feature or task to implement, exactly as the user described it."
        ));

        tools.add(toolDef(
                "review_directory",
                "Use this tool whenever the user asks you to review, audit, or analyse all " +
                "the source code in a project directory. " +
                "Walks the given directory on the router machine, groups .java files by package, " +
                "and runs the full Coder + dual-Critic review pipeline on each package. " +
                "Returns one report section per package. Expect several minutes for a typical " +
                "project (three model calls per package chunk).",
                "path",
                "Absolute filesystem path to the directory to review (e.g. /home/user/myproject/src/main/java). " +
                "Must be a path that exists on the router machine."
        ));

        tools.add(toolDef(
                "generate_image",
                "Use this tool whenever the user asks you to generate, create, draw, paint, " +
                "produce, or visualise any image, picture, photo, illustration, artwork, or " +
                "other visual content. " +
                "This is the ONLY way to actually produce an image — do NOT describe what an " +
                "image would look like instead of calling this tool. " +
                "Generates a PNG image using a local AI image model and returns it inline so " +
                "it appears directly in the conversation. " +
                "Takes 15–90 seconds to complete.",
                "prompt",
                "A detailed visual description of the image to generate: subject, style, " +
                "mood, lighting, colours, and composition. More detail produces better results."
        ));

        ObjectNode result = mapper.createObjectNode();
        result.set("tools", tools);
        return success(id, result);
    }

    private ResponseEntity<ObjectNode> handleToolsCall(JsonNode id, JsonNode body,
                                                        String sessionId) {
        JsonNode params    = body.path("params");
        String toolName    = params.path("name").asText("");
        JsonNode arguments = params.path("arguments");

        String memoryKey = (sessionId != null && !sessionId.isBlank())
                ? "mcp:" + sessionId
                : "mcp:" + UUID.randomUUID();

        // Tools return an ArrayNode of MCP content blocks.
        // Text tools produce a single {"type":"text","text":"..."} block.
        // generate_image produces [{"type":"text",...}, {"type":"image","data":"...","mimeType":"image/png"}].
        ArrayNode content;
        boolean isError = false;

        try {
            content = switch (toolName) {
                case "deep_code_review"   -> textContent(deepCodeReview(arguments, memoryKey));
                case "generate_with_plan" -> textContent(generateWithPlan(arguments, memoryKey));
                case "review_directory"   -> textContent(reviewDirectory(arguments, memoryKey));
                case "generate_image"     -> generateImage(arguments);
                default -> throw new IllegalArgumentException("Unknown tool: " + toolName);
            };
        } catch (Exception e) {
            log.error("MCP tool '{}' threw: {}", toolName, e.getMessage(), e);
            content = textContent("Tool execution failed: " + e.getMessage());
            isError = true;
        }

        ObjectNode result = mapper.createObjectNode();
        result.set("content", content);
        result.put("isError", isError);

        return success(id, result);
    }

    // ── Tool implementations ──────────────────────────────────────────────────

    private String deepCodeReview(JsonNode arguments, String memoryKey) {
        String code = arguments.path("code").asText("").strip();
        if (code.isEmpty()) throw new IllegalArgumentException("'code' argument is required");
        return runReviewPipeline(code, memoryKey);
    }
    /**
     * Text-to-image generation via a direct call to Ollama's /api/generate endpoint.

     *
     * OllamaImageModel does not exist in langchain4j-ollama:1.0.0-beta1 (it was
     * added much later). Rather than upgrading the whole BOM, we call Ollama's
     * HTTP API directly — which is exactly what OllamaImageModel does internally.
     *
     * Ollama /api/generate with an image model returns the generated image as
     * Base64-encoded PNG data in the "response" field of the JSON response body.
     *
     * Returns two MCP content blocks:
     *   1. {"type":"text"}  — confirmation line with the prompt and model info
     *   2. {"type":"image"} — raw Base64 PNG; Claude Code renders it inline
     *
     * Config (application.properties):
     *   cluster.image.url     — Ollama base URL  (default: http://10.0.1.251:11434)
     *   cluster.image.model   — model name       (e.g. x/z-image-turbo)
     *   cluster.image.width   — width in pixels  (0 = model default)
     *   cluster.image.height  — height in pixels (0 = model default)
     *   cluster.image.timeout — HTTP timeout     (e.g. 300s)
     *
     * Image generation is stateless — no memoryKey is used.
     */
    private ArrayNode generateImage(JsonNode arguments) throws IOException, InterruptedException {
        String prompt = arguments.path("prompt").asText("").strip();
        if (prompt.isEmpty()) throw new IllegalArgumentException("'prompt' argument is required");

        log.info("generate_image: model='{}' prompt='{}'", imageModelName, prompt);

        // Build the Ollama request body
        ObjectNode requestBody = mapper.createObjectNode();
        requestBody.put("model", imageModelName);
        requestBody.put("prompt", prompt);
        requestBody.put("stream", false);

        // Pass width/height as Ollama options when explicitly configured
        if (imageWidth > 0 || imageHeight > 0) {
            ObjectNode options = mapper.createObjectNode();
            if (imageWidth  > 0) options.put("width",  imageWidth);
            if (imageHeight > 0) options.put("height", imageHeight);
            requestBody.set("options", options);
        }

        // Parse the timeout from the "60s" / "300s" format used elsewhere in the project
        long timeoutSeconds = 300;
        if (imageTimeout != null && imageTimeout.endsWith("s")) {
            try { timeoutSeconds = Long.parseLong(imageTimeout.substring(0, imageTimeout.length() - 1)); }
            catch (NumberFormatException ignored) {}
        }

        // Force HTTP/1.1: Java's HttpClient prefers HTTP/2 by default; Ollama's HTTP/2
        // implementation can silently drop or truncate large image responses. curl uses
        // HTTP/1.1 by default which is why the same request succeeds there.
        // Explicit UTF-8 charset on the body publisher avoids platform-default encoding.
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .version(java.net.http.HttpClient.Version.HTTP_1_1)
                .build();

        String requestJson = mapper.writeValueAsString(requestBody);
        log.debug("generate_image request body: {}", requestJson);

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(imageUrl + "/api/generate"))
                .header("Content-Type", "application/json; charset=utf-8")
                .timeout(Duration.ofSeconds(timeoutSeconds))
                .POST(HttpRequest.BodyPublishers.ofString(requestJson, java.nio.charset.StandardCharsets.UTF_8))
                .build();

        HttpResponse<String> httpResponse = client.send(request,
                HttpResponse.BodyHandlers.ofString());

        if (httpResponse.statusCode() != 200) {
            throw new IllegalStateException(
                    "Ollama returned HTTP " + httpResponse.statusCode()
                    + " from " + imageUrl + " — " + httpResponse.body());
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
                    "Ollama returned no image data in the 'image' or 'response' field. " +
                    "Ensure '" + imageModelName + "' is an image-generation model " +
                    "(not a chat model) and is pulled on the server: " +
                    "ollama pull " + imageModelName);
        }

        // Some models prefix with a data-URL scheme; strip it so the MCP image
        // block receives only the raw Base64 data as the spec requires.
        if (base64Data.contains(",")) {
            base64Data = base64Data.substring(base64Data.indexOf(',') + 1);
        }

        log.info("generate_image: received {} Base64 chars (~{} KB PNG)",
                base64Data.length(), base64Data.length() * 3 / 4 / 1024);

        ArrayNode content = mapper.createArrayNode();

        ObjectNode textBlock = mapper.createObjectNode();
        textBlock.put("type", "text");
        textBlock.put("text", "Generated image for prompt: \"" + prompt + "\""
                + "  (model: " + imageModelName + ")");
        content.add(textBlock);

        ObjectNode imageBlock = mapper.createObjectNode();
        imageBlock.put("type", "image");
        imageBlock.put("data", base64Data);
        imageBlock.put("mimeType", "image/png");
        content.add(imageBlock);

        return content;
    }

    private String generateWithPlan(JsonNode arguments, String memoryKey) {
        String description = arguments.path("description").asText("").strip();
        if (description.isEmpty()) throw new IllegalArgumentException("'description' argument is required");

        String plan = plannerAgent.plan(memoryKey, description);

        String code = coderAgent.code(memoryKey,
                "Implement the following plan step by step:\n\n" + plan
                + "\n\nOriginal requirement: " + description);

        String criticReport = routerController.parallelCriticReview(memoryKey, code);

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

    /**
     * Walks a directory server-side, groups .java files by package directory,
     * splits packages that exceed MAX_CHUNK_CHARS into sequential sub-chunks,
     * runs the full review pipeline on each chunk, and returns a structured report.
     */
    private String reviewDirectory(JsonNode arguments, String memoryKey) throws IOException {
        String pathStr = arguments.path("path").asText("").strip();
        if (pathStr.isEmpty()) throw new IllegalArgumentException("'path' argument is required");

        Path root = Path.of(pathStr);
        if (!Files.isDirectory(root)) {
            throw new IllegalArgumentException("Not a directory: " + pathStr);
        }

        // Use walkFileTree — visitFileFailed() skips inaccessible paths (AccessDeniedException)
        // instead of propagating UncheckedIOException and aborting the walk.
        List<Path> allFiles = new ArrayList<>();
        try {
            Files.walkFileTree(root, new java.nio.file.SimpleFileVisitor<>() {
                @Override
                public java.nio.file.FileVisitResult visitFile(Path file,
                        java.nio.file.attribute.BasicFileAttributes attrs) {
                    if (file.getFileName() != null
                            && file.getFileName().toString().endsWith(".java")) {
                        allFiles.add(file);
                    }
                    return java.nio.file.FileVisitResult.CONTINUE;
                }
                @Override
                public java.nio.file.FileVisitResult visitFileFailed(Path file, IOException exc) {
                    log.warn("review_directory: skipping inaccessible path {} — {}", file, exc.getMessage());
                    return java.nio.file.FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            throw new RuntimeException("Failed to walk directory " + root + ": " + e.getMessage(), e);
        }
        allFiles.sort(null);

        if (allFiles.isEmpty()) {
            return "No .java files found under: " + pathStr;
        }

        // Group by parent directory (each directory = one Java package)
        Map<Path, List<Path>> byPackage = new LinkedHashMap<>();
        for (Path file : allFiles) {
            byPackage.computeIfAbsent(file.getParent(), k -> new ArrayList<>()).add(file);
        }

        // Pre-compute all review chunks so we know the total before logging begins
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

        log.info("review_directory: {} files across {} packages → {} review chunks — path={}",
                allFiles.size(), byPackage.size(), chunks.size(), pathStr);

        // ── Report header ──────────────────────────────────────────────────────
        StringBuilder report = new StringBuilder();
        report.append("# Project Directory Review\n\n");
        report.append("**Path:** `").append(pathStr).append("`  \n");
        report.append("**Packages:** ").append(byPackage.size());
        report.append("  |  **Review chunks:** ").append(chunks.size());
        report.append("  |  **Files:** ").append(allFiles.size()).append("\n\n");

        report.append("**Files reviewed:**\n");
        for (Path file : allFiles) {
            report.append("- `").append(root.relativize(file)).append("`\n");
        }
        report.append("\n");

        // ── Per-chunk review ───────────────────────────────────────────────────
        for (int i = 0; i < chunks.size(); i++) {
            ReviewChunk chunk = chunks.get(i);
            log.info("review_directory: processing chunk {}/{} — {}", i + 1, chunks.size(), chunk.heading());

            String chunkMemoryKey = memoryKey + ":chunk:" + (i + 1);
            String review = runReviewPipeline(chunk.code(), chunkMemoryKey);

            report.append("---\n\n");
            report.append("## ").append(chunk.heading()).append("\n\n");
            report.append(review).append("\n\n");
        }

        return report.toString();
    }

    /**
     * Splits a list of source files into content strings that each fit within
     * MAX_CHUNK_CHARS. Each file is prefixed with a path comment so the models
     * know which file they are looking at. Files are never split mid-way; if a
     * single file is larger than MAX_CHUNK_CHARS it occupies its own chunk.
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
                log.warn("review_directory: skipping unreadable file {} — {}", file, e.getMessage());
                continue;
            }
            String block = header + content + "\n\n";

            // Flush current chunk before adding this file if it would overflow.
            // Exception: if the current chunk is still empty the file is larger
            // than MAX_CHUNK_CHARS — send it alone rather than skipping it.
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

    // ── Shared review pipeline ────────────────────────────────────────────────

    /**
     * Runs the standard Coder → parallel-Critics pipeline on a string of source
     * code. Used by both deep_code_review (single snippet) and review_directory
     * (one call per chunk).
     */
    private String runReviewPipeline(String code, String memoryKey) {
        String improved = coderAgent.code(memoryKey,
                "Review the following code and suggest concrete improvements:\n\n" + code);

        String criticReport = routerController.parallelCriticReview(memoryKey,
                "Original code:\n\n" + code + "\n\nImproved version:\n\n" + improved);

        return """
                ### Coder — Improvement Suggestions

                %s

                ---

                %s
                """.formatted(improved, criticReport);
    }

    // ── Content block helpers ─────────────────────────────────────────────────

    /** Wraps a plain string in a single-element MCP text content array. */
    private ArrayNode textContent(String text) {
        ObjectNode block = mapper.createObjectNode();
        block.put("type", "text");
        block.put("text", text);
        ArrayNode content = mapper.createArrayNode();
        content.add(block);
        return content;
    }

    // ── JSON-RPC helpers ──────────────────────────────────────────────────────

    private ResponseEntity<ObjectNode> success(JsonNode id, ObjectNode result) {
        return ResponseEntity.ok(jsonRpcResult(id, result));
    }

    private ObjectNode jsonRpcResult(JsonNode id, ObjectNode result) {
        ObjectNode response = mapper.createObjectNode();
        response.put("jsonrpc", "2.0");
        response.set("id", id);
        response.set("result", result);
        return response;
    }

    /** Protocol-level error (unknown method etc.). Tool failures use isError=true instead. */
    private ResponseEntity<ObjectNode> jsonRpcError(JsonNode id, int code, String message) {
        ObjectNode error = mapper.createObjectNode();
        error.put("code", code);
        error.put("message", message);

        ObjectNode response = mapper.createObjectNode();
        response.put("jsonrpc", "2.0");
        response.set("id", id);
        response.set("error", error);

        return ResponseEntity.ok(response);
    }

    /** Builds a single-required-string-parameter tool definition with correct MCP inputSchema. */
    private ObjectNode toolDef(String name, String description,
                                String paramName, String paramDesc) {
        ObjectNode paramSchema = mapper.createObjectNode();
        paramSchema.put("type", "string");
        paramSchema.put("description", paramDesc);

        ObjectNode properties = mapper.createObjectNode();
        properties.set(paramName, paramSchema);

        ArrayNode required = mapper.createArrayNode();
        required.add(paramName);

        ObjectNode inputSchema = mapper.createObjectNode();
        inputSchema.put("type", "object");
        inputSchema.set("properties", properties);
        inputSchema.set("required", required);

        ObjectNode tool = mapper.createObjectNode();
        tool.put("name", name);
        tool.put("description", description);
        tool.set("inputSchema", inputSchema);
        return tool;
    }
}
