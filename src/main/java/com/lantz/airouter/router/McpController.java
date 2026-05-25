package com.lantz.airouter.router;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lantz.airouter.agents.CoderAgent;
import com.lantz.airouter.agents.PlannerAgent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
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
                "Runs a code snippet through the Coder agent for improvement suggestions, " +
                "then through both Critic agents in parallel — Critic 1 focuses on correctness " +
                "and bugs, Critic 2 on design quality and security. Returns all three analyses " +
                "as a structured report. For whole-project reviews use review_directory instead.",
                "code",
                "Source code to review. Paste the full file or the relevant snippet."
        ));

        tools.add(toolDef(
                "generate_with_plan",
                "Full multi-agent code generation pipeline: the Planner decomposes the " +
                "feature description into an ordered implementation plan, the Coder implements " +
                "each step, then both Critics review the output in parallel. Returns the plan, " +
                "the generated code, and both review reports.",
                "description",
                "Feature description or task specification to implement."
        ));

        tools.add(toolDef(
                "review_directory",
                "Server-side whole-project review. Walks a directory on the router machine, " +
                "collects all .java files, groups them by package, and runs the full Coder + " +
                "dual-Critic review pipeline on each package (splitting large packages into " +
                "sub-chunks to respect the models' context windows). Returns one structured " +
                "report section per package. Expect one to several minutes for a typical project " +
                "— each chunk requires three sequential model calls (Coder then two Critics in parallel).",
                "path",
                "Absolute path to the directory containing the Java source files to review, " +
                "e.g. /Users/brian/git/myproject/src/main/java"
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

        String text;
        boolean isError = false;

        try {
            text = switch (toolName) {
                case "deep_code_review"   -> deepCodeReview(arguments, memoryKey);
                case "generate_with_plan" -> generateWithPlan(arguments, memoryKey);
                case "review_directory"   -> reviewDirectory(arguments, memoryKey);
                default -> throw new IllegalArgumentException("Unknown tool: " + toolName);
            };
        } catch (Exception e) {
            log.error("MCP tool '{}' threw: {}", toolName, e.getMessage(), e);
            text    = "Tool execution failed: " + e.getMessage();
            isError = true;
        }

        ObjectNode textBlock = mapper.createObjectNode();
        textBlock.put("type", "text");
        textBlock.put("text", text);

        ArrayNode content = mapper.createArrayNode();
        content.add(textBlock);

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

        // Collect all .java files, sorted for deterministic ordering
        List<Path> allFiles;
        try (var stream = Files.walk(root)) {
            allFiles = stream
                    .filter(p -> p.getFileName().toString().endsWith(".java"))
                    .sorted()
                    .collect(Collectors.toList());
        }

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
