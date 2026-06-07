package com.lantz.airouter.tools;

import com.lantz.mcpserver.config.McpToolProvider;
import com.lantz.mcpserver.pojo.ToolDefinition;
import com.lantz.mcpserver.pojo.ToolParameter;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.lantz.protocol.interfaces.LocalConfig;
import com.lantz.protocol.interfaces.ProgressContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;

/**
 * Implements {@link McpToolProvider} for the private AI cluster.
 *
 * The only abstract method is {@link #toolDefinitions()} — a list of
 * {@link ToolDefinition} instances that each carry name, description,
 * parameter metadata, prompt-detection logic, and execution logic.
 * {@link McpToolProvider#findMcpTool}, {@link McpToolProvider#dispatchToolCall},
 * and {@link McpToolProvider#getToolInfo} are all derived from that list
 * via default methods on the interface.
 *
 * Tool descriptions (previously {@code @Tool}/{@code @P} on ClusterTools) are
 * now embedded in the {@code ToolDefinition.of()} calls below, making
 * LangChain4j annotations unnecessary for MCP purposes.
 *
 * Implementation note: ClusterTools is still injected for its method bodies
 * (image HTTP call, agent orchestration, directory walking). Only the
 * annotation-based metadata has moved here.
 */
@Component
public class ClusterMcpTools implements McpToolProvider {

    private static final Logger log = LoggerFactory.getLogger(ClusterMcpTools.class);

    private final List<ToolDefinition> tools;
    private final LocalConfig          localConfig;

    /**
     * Constructs McpTools combining the cluster's own tools with any external tools
     * discovered by {@code ExternalMcpRegistry} from bundled MCP server JARs.
     *
     * @param clusterTools provides implementations for the cluster's internal tools
     * @param localConfig  supplies external tool definitions (via {@code LocalConfig#allToolDefinitions()})
     *                     which are appended to the internal tool list
     */
    public ClusterMcpTools(ClusterTools clusterTools, LocalConfig localConfig) {
        this.localConfig = localConfig;
        // ── Internal cluster tools ─────────────────────────────────────────────
        List<ToolDefinition> internal = List.of(

            ToolDefinition.of(
                "generate_image",
                "Use this tool whenever the user asks you to generate, create, draw, paint, " +
                "produce, or visualise any image, picture, photo, illustration, artwork, or " +
                "other visual content. " +
                "This is the ONLY way to actually produce an image — do NOT describe what an " +
                "image would look like instead of calling this tool. " +
                "Generates a PNG image using a local AI image model and returns it inline. " +
                "Takes 15–90 seconds to complete.",
                List.of(new ToolParameter("prompt",
                        "A detailed visual description of the image to generate: subject, style, " +
                        "mood, lighting, colours, and composition. More detail produces better results.")),
                ClusterMcpTools::isImageRequest,
                (args, key) -> generateImageContent(args, clusterTools)),

            ToolDefinition.of(
                "deep_code_review",
                "Use this tool whenever the user asks you to review, critique, analyse, or " +
                "check source code for quality, bugs, or improvements. " +
                "Passes the code through a Coder agent for improvement suggestions, then " +
                "through two Critic agents in parallel (Critic 1: correctness and bugs; " +
                "Critic 2: design quality and security). " +
                "Returns a structured multi-part report. " +
                "For reviewing an entire project directory use review_directory instead.",
                List.of(new ToolParameter("code",
                        "The complete source code to review — paste the full file or the relevant snippet.")),
                ClusterMcpTools::isCodeReviewRequest,
                (args, key) -> textContent(clusterTools.deepCodeReview(arg(args, "code")))),

            ToolDefinition.of(
                "review_file",
                "Use this tool whenever the user asks you to review, analyse, or check a " +
                "single source file. " +
                "Reads the file from the router machine's filesystem and runs the full " +
                "Coder improvement pass + dual-Critic review pipeline on it. " +
                "For reviewing an entire project directory use review_directory instead.",
                List.of(new ToolParameter("path",
                        "Path to the file to review. Must start with one of: / (absolute), " +
                        "./ (relative to working directory), or ~/ (home directory). " +
                        "Examples: /home/user/project/Foo.java, ./src/main/java/Foo.java, ~/project/Foo.java. " +
                        "Pass the path exactly as given by the user without any modification.")),
                ClusterMcpTools::isReviewFileRequest,
                (args, key) -> textContent(clusterTools.reviewFile(arg(args, "path")))),

            ToolDefinition.of(
                "review_directory",
                "Use this tool whenever the user asks you to review, audit, or analyse all " +
                "the source code in a project directory. " +
                "Walks the given directory on the router machine, groups .java files by package, " +
                "and runs the full Coder + dual-Critic review pipeline on each package. " +
                "Returns one report section per package. Expect several minutes for a typical project.",
                List.of(new ToolParameter("path",
                        "Path to the directory to review. Must start with one of: / (absolute), " +
                        "./ (relative to working directory), ~/ (home directory), or pass . alone " +
                        "to review the current working directory. " +
                        "Examples: /home/user/project, ./src/main/java, ~/project, . " +
                        "Pass the path exactly as given by the user without any modification.")),
                ClusterMcpTools::isReviewDirectoryRequest,
                (args, key) -> textContent(clusterTools.reviewDirectory(arg(args, "path")))),

            ToolDefinition.of(
                "generate_with_plan",
                "Use this tool whenever the user asks you to implement, build, or create a " +
                "software feature, component, or system. " +
                "Runs a full multi-agent pipeline: Planner decomposes the requirement into a " +
                "numbered implementation plan, Coder implements each step, then both Critics " +
                "review the result in parallel. " +
                "Returns the plan, the generated code, and both review reports.",
                List.of(new ToolParameter("description",
                        "The software feature or task to implement, exactly as the user described it.")),
                ClusterMcpTools::isGenerateWithPlanRequest,
                (args, key) -> textContent(clusterTools.generateWithPlan(arg(args, "description"))))
        );

        // ── External tools from auto-discovered MCP servers ───────────────────
        // ExternalMcpRegistry scans classpath:/mcp/*.jar, launches each as a
        // subprocess, calls listTools(), and converts the results to ToolDefinitions.
        // New MCP servers just need their JAR dropped in src/main/resources/mcp/.
        List<ToolDefinition> external = localConfig.allToolDefinitions();
        log.info("McpTools: {} internal tool(s), {} external tool(s) from LocalConfig",
                internal.size(), external.size());

        List<ToolDefinition> all = new java.util.ArrayList<>(internal);
        all.addAll(external);
        this.tools = java.util.Collections.unmodifiableList(all);

        // Evict any stale cache entry for this class so the FIRST call to getToolInfo()
        // always builds from the just-constructed tool list.  The static TOOL_CATALOG_CACHE
        // on McpToolProvider persists across Spring bean restarts within the same JVM, so a
        // cache entry from a previous context (e.g. during test runs or hot-reload) could
        // return a list that omits external tools discovered by ExternalMcpRegistry.
        McpToolProvider.TOOL_CATALOG_CACHE.remove(this.getClass());
        log.info("McpTools: tool catalog ready — {} tool(s): {}",
                this.tools.size(),
                this.tools.stream().map(ToolDefinition::name).toList());
    }

    @Override
    public List<ToolDefinition> toolDefinitions() {
        return tools;
    }

    /**
     * Wires the SSE progress sink into {@link ProgressContext} so that tool
     * implementations (e.g. {@code ClusterTools.reviewDirectory}) emit
     * {@code notifications/progress} SSE events back to Claude Code while running.
     * Called with {@code null} to clear the sink after the tool call completes.
     *
     * @param sink the progress consumer supplied by the SSE transport, or {@code null}
     */
    @Override
    public void onToolCallProgress(java.util.function.Consumer<String> sink) {
        if (sink != null) ProgressContext.set(sink);
        else              ProgressContext.clear();
    }

    /**
     * Produces the user message injected into the conversation when a prompt slash
     * command is invoked (e.g. {@code /mcp__private-cluster__generate_image}).
     *
     * <p>Each message is crafted to trigger the corresponding {@code is*Request}
     * detection predicate in {@link #toolDefinitions()} so the router fires the
     * correct tool automatically:</p>
     * <ul>
     *   <li>{@code generate_image}     — "Please generate an image: {prompt}"
     *       → {@link #isImageRequest} matches ("generate" + "image")</li>
     *   <li>{@code deep_code_review}   — wraps code in fences
     *       → {@link #isCodeReviewRequest} matches ("review" + code block)</li>
     *   <li>{@code generate_with_plan} — "Please generate with a plan: {description}"
     *       → {@link #isGenerateWithPlanRequest} matches</li>
     *   <li>{@code review_directory}   — "Please review directory: {path}"
     *       → {@link #isReviewDirectoryRequest} matches</li>
     *   <li>External tools (default)   — "Use {toolName}: {value}"; the tool name
     *       contains the keywords (e.g. "get_weather_forecast" → "weather")</li>
     * </ul>
     */
    @Override
    public String buildPromptMessage(ToolDefinition tool,
                                     com.fasterxml.jackson.databind.JsonNode args) {
        return switch (tool.name()) {
            case "generate_image" ->
                    "Please generate an image: " + args.path("prompt").asText();
            case "deep_code_review" ->
                    "Please review this code:\n```\n" + args.path("code").asText() + "\n```";
            case "generate_with_plan" ->
                    "Please generate with a plan: " + args.path("description").asText();
            case "review_file" ->
                    "Please review file: " + args.path("path").asText();
            case "review_directory" ->
                    "Please review directory: " + args.path("path").asText();
            // External tools — delegate to LocalConfig which owns the
            // tool-specific prompt templates for this deployment.
            default -> {
                String external = localConfig.buildPromptMessage(tool, args);
                yield external != null ? external : McpToolProvider.super.buildPromptMessage(tool, args);
            }
        };
    }

    @Value("${mcp.server.name:private-cluster}")
    private String mcpServerName;

    @Value("${mcp.server.version:1.0.0}")
    private String mcpServerVersion;

    @Override
    public String mcpServerName() { return mcpServerName; }

    @Override
    public String mcpServerVersion() { return mcpServerVersion; }

    // ── Static prompt-detection methods ──────────────────────────────────────
    // Passed as method references to ToolDefinition.of() above.
    // Routing/detection concern — kept here rather than in ClusterTools.

    /**
     * Returns {@code true} if the prompt appears to be an image-generation request
     * (requires both an action verb and an image-type noun).
     *
     * @param prompt the user prompt to test
     * @return {@code true} if this looks like an image request
     */
    public static boolean isImageRequest(String prompt) {
        if (prompt == null || prompt.isBlank()) return false;
        String lower = prompt.toLowerCase();
        boolean hasVerb = lower.contains("generate") || lower.contains("create")
                || lower.contains("draw")    || lower.contains("make")
                || lower.contains("paint")   || lower.contains("render")
                || lower.contains("produce");
        boolean hasNoun = lower.contains("image")         || lower.contains("picture")
                || lower.contains("photo")        || lower.contains("photograph")
                || lower.contains("illustration") || lower.contains("artwork")
                || lower.contains("painting")     || lower.contains("drawing")
                || lower.contains("portrait")     || lower.contains("landscape");
        return hasVerb && hasNoun;
    }

    /**
     * Returns {@code true} if the prompt contains a code block and a review-intent keyword.
     *
     * @param prompt the user prompt to test
     * @return {@code true} if this looks like a deep code review request
     */
    public static boolean isCodeReviewRequest(String prompt) {
        if (prompt == null || prompt.isBlank()) return false;
        String lower = prompt.toLowerCase();
        boolean hasReviewIntent = lower.contains("review") || lower.contains("critique")
                || lower.contains("check this code") || lower.contains("deep_code_review");
        boolean hasCode = prompt.contains("```");
        return hasReviewIntent && hasCode;
    }

    /**
     * Returns {@code true} if the prompt requests planner-guided code generation.
     *
     * @param prompt the user prompt to test
     * @return {@code true} if this looks like a generate-with-plan request
     */
    public static boolean isGenerateWithPlanRequest(String prompt) {
        if (prompt == null || prompt.isBlank()) return false;
        String lower = prompt.toLowerCase();
        return lower.contains("generate_with_plan")
                || lower.contains("generate with a plan")
                || lower.contains("implement with a plan")
                || lower.contains("build with a plan")
                || lower.contains("create with a plan");
    }

    /**
     * Returns {@code true} if the prompt requests a directory-wide code review
     * (requires an audit/review verb and a filesystem path).
     *
     * @param prompt the user prompt to test
     * @return {@code true} if this looks like a review-directory request
     */
    public static boolean isReviewDirectoryRequest(String prompt) {
        if (prompt == null || prompt.isBlank()) return false;
        String lower = prompt.toLowerCase();
        boolean hasVerb = lower.contains("review directory") || lower.contains("review folder")
                || lower.contains("review the directory") || lower.contains("review the project")
                || lower.contains("review_directory")     || lower.contains("audit")
                || lower.contains("analyse")              || lower.contains("analyze");
        boolean hasPath = prompt.matches("(?s).*(?:~/|\\./|/)[\\w.~-]+(?:/[\\w.~-]+)*.*")
                       || prompt.matches("(?s).*(\\s|:)\\.(\\s|$).*");
        return hasVerb && hasPath;
    }

    /**
     * Returns {@code true} if the prompt requests a single-file code review.
     *
     * @param prompt the user prompt to test
     * @return {@code true} if this looks like a review-file request
     */
    public static boolean isReviewFileRequest(String prompt) {
        if (prompt == null || prompt.isBlank()) return false;
        String lower = prompt.toLowerCase();
        boolean hasVerb = lower.contains("review file") || lower.contains("review_file")
                || lower.contains("review this file") || lower.contains("check file")
                || lower.contains("analyse file") || lower.contains("analyze file");
        boolean hasPath = prompt.matches("(?s).*(?:~/|\\./|/)[\\w.~-]+(?:/[\\w.~-]+)*.*");
        return hasVerb && hasPath;
    }

    // ── Private helpers ───────────────────────────────────────────────────────

    private static ArrayNode generateImageContent(JsonNode arguments, ClusterTools clusterTools)
            throws Exception {
        String prompt = arg(arguments, "prompt");
        String result = clusterTools.generateImage(prompt);

        String imageUrl = "";
        for (String line : result.split("\n"))
            if (line.startsWith("URL:")) { imageUrl = line.substring(4).strip(); break; }

        JsonNodeFactory f = JsonNodeFactory.instance;
        ArrayNode content = f.arrayNode();
        content.add(f.objectNode().put("type", "text").put("text", result));

        if (!imageUrl.isBlank()) {
            String filename = imageUrl.substring(imageUrl.lastIndexOf('/') + 1);
            Path imagePath = Path.of("/tmp/ai-router-images").resolve(filename);
            if (Files.exists(imagePath)) {
                String base64 = Base64.getEncoder().encodeToString(Files.readAllBytes(imagePath));
                content.add(f.objectNode()
                        .put("type", "image").put("data", base64).put("mimeType", "image/png"));
            }
        }
        return content;
    }

    private static String arg(JsonNode arguments, String name) {
        String value = arguments.path(name).asText("").strip();
        if (value.isEmpty()) throw new IllegalArgumentException("'" + name + "' argument is required");
        return value;
    }

    private static ArrayNode textContent(String text) {
        return JsonNodeFactory.instance.arrayNode()
                .add(JsonNodeFactory.instance.objectNode().put("type", "text").put("text", text));
    }

}
