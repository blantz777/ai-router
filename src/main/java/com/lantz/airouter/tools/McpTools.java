package com.lantz.airouter.tools;

import com.lantz.mcp.McpToolProvider;
import com.lantz.mcp.ToolDefinition;
import com.lantz.mcp.ToolParameter;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
public class McpTools implements McpToolProvider {

    private static final Logger log = LoggerFactory.getLogger(McpTools.class);

    private final List<ToolDefinition> tools;

    /**
     * Constructs McpTools combining the cluster's own tools with any external tools
     * discovered by {@link ExternalMcpRegistry} from bundled MCP server JARs.
     *
     * @param clusterTools       provides implementations for the cluster's internal tools
     * @param externalMcpRegistry auto-discovers external MCP servers and their tools;
     *                            its {@link ExternalMcpRegistry#allToolDefinitions()} is
     *                            appended to the internal list
     */
    public McpTools(ClusterTools clusterTools, ExternalMcpRegistry externalMcpRegistry) {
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
                McpTools::isImageRequest,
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
                McpTools::isCodeReviewRequest,
                (args, key) -> textContent(clusterTools.deepCodeReview(arg(args, "code")))),

            ToolDefinition.of(
                "review_directory",
                "Use this tool whenever the user asks you to review, audit, or analyse all " +
                "the source code in a project directory. " +
                "Walks the given directory on the router machine, groups .java files by package, " +
                "and runs the full Coder + dual-Critic review pipeline on each package. " +
                "Returns one report section per package. Expect several minutes for a typical project.",
                List.of(new ToolParameter("path",
                        "Absolute filesystem path to the directory to review. " +
                        "Must be a path that exists on the router machine.")),
                McpTools::isReviewDirectoryRequest,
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
                McpTools::isGenerateWithPlanRequest,
                (args, key) -> textContent(clusterTools.generateWithPlan(arg(args, "description"))))
        );

        // ── External tools from auto-discovered MCP servers ───────────────────
        // ExternalMcpRegistry scans classpath:/mcp/*.jar, launches each as a
        // subprocess, calls listTools(), and converts the results to ToolDefinitions.
        // New MCP servers just need their JAR dropped in src/main/resources/mcp/.
        List<ToolDefinition> external = externalMcpRegistry.allToolDefinitions();
        log.info("McpTools: {} internal tool(s), {} external tool(s) from ExternalMcpRegistry",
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
            case "review_directory" ->
                    "Please review directory: " + args.path("path").asText();
            // External tools from ExternalMcpRegistry — natural templates keep the
            // injected message readable for both detection predicates and narration.
            case "get_weather_forecast" ->
                    "Weather forecast for " + args.path("location").asText();
            default ->
                    McpToolProvider.super.buildPromptMessage(tool, args);
        };
    }

    @Override
    public String mcpServerName() { return "private-cluster"; }

    @Override
    public String mcpServerVersion() { return "1.0.0"; }

    // ── Static prompt-detection methods ──────────────────────────────────────
    // Passed as method references to ToolDefinition.of() above.
    // Routing/detection concern — kept here rather than in ClusterTools.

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

    public static boolean isCodeReviewRequest(String prompt) {
        if (prompt == null || prompt.isBlank()) return false;
        String lower = prompt.toLowerCase();
        boolean hasReviewIntent = lower.contains("review") || lower.contains("critique")
                || lower.contains("check this code") || lower.contains("deep_code_review");
        boolean hasCode = prompt.contains("```");
        return hasReviewIntent && hasCode;
    }

    public static boolean isGenerateWithPlanRequest(String prompt) {
        if (prompt == null || prompt.isBlank()) return false;
        String lower = prompt.toLowerCase();
        return lower.contains("generate_with_plan")
                || lower.contains("generate with a plan")
                || lower.contains("implement with a plan")
                || lower.contains("build with a plan")
                || lower.contains("create with a plan");
    }

    public static boolean isReviewDirectoryRequest(String prompt) {
        if (prompt == null || prompt.isBlank()) return false;
        String lower = prompt.toLowerCase();
        boolean hasVerb = lower.contains("review directory") || lower.contains("review folder")
                || lower.contains("review the directory") || lower.contains("review the project")
                || lower.contains("review_directory")     || lower.contains("audit")
                || lower.contains("analyse")              || lower.contains("analyze");
        boolean hasPath = prompt.matches("(?s).*[/~][\\w./~-]{4,}.*");
        return hasVerb && hasPath;
    }

    // ── Router helper ─────────────────────────────────────────────────────────

    /**
     * Builds the tool_use input JSON for the given tool name by extracting the
     * relevant content from the natural-language prompt.
     *
     * <p>Internal cluster tools use explicit extraction logic (code blocks, file
     * paths, etc.).  For all other tools — including dynamically discovered external
     * tools from {@link ExternalMcpRegistry} — the first parameter declared in the
     * tool's {@link com.lantz.mcp.ToolDefinition} is looked up from {@code provider}
     * and the prompt is used as its value.  This ensures the correct parameter name
     * (e.g. {@code "location"} for a weather tool) is used rather than the generic
     * {@code "input"} fallback, which would cause the downstream MCP server to reject
     * the call with a missing-parameter error.</p>
     *
     * @param mapper   Jackson ObjectMapper for node creation
     * @param provider the McpToolProvider whose tool definitions are consulted for
     *                 parameter name lookup when the tool is not an internal cluster tool
     * @param toolName the MCP tool name to build arguments for
     * @param prompt   the (already-stripped) user prompt
     * @return an ObjectNode of tool arguments ready to embed in a tool_use SSE block
     */
    public static ObjectNode buildToolArguments(ObjectMapper mapper,
                                                 com.lantz.mcp.McpToolProvider provider,
                                                 String toolName, String prompt) {
        ObjectNode args = mapper.createObjectNode();
        switch (toolName) {
            // ── Internal cluster tools — explicit argument extraction ──────────
            case "generate_image"     -> args.put("prompt",      prompt);
            case "deep_code_review"   -> args.put("code",        extractCodeBlock(prompt));
            case "review_directory"   -> args.put("path",        extractPath(prompt));
            case "generate_with_plan" -> args.put("description", prompt);

            // ── External / dynamically discovered tools ───────────────────────
            // Look up the tool's first parameter name and extract a clean value.
            // The prompt is a natural-language sentence; downstream MCP servers
            // expect a specific value (e.g. a city name, not the whole question).
            default -> {
                String paramName = provider.toolDefinitions().stream()
                        .filter(t -> t.name().equalsIgnoreCase(toolName))
                        .findFirst()
                        .flatMap(td -> td.parameters().isEmpty()
                                ? java.util.Optional.empty()
                                : java.util.Optional.of(td.parameters().get(0).name()))
                        .orElse("input");
                String value = extractParamValue(paramName, prompt);
                args.put(paramName, value);
            }
        }
        return args;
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

    /**
     * Extracts a clean, concise value for an external tool parameter from a
     * natural-language prompt.
     *
     * <p>The prompt is what the user typed ("what is the weather today in New Orleans?").
     * External MCP servers expect a specific value ("New Orleans"), not the full sentence.
     * This method applies heuristics based on the parameter name:</p>
     *
     * <ul>
     *   <li>{@code location} — strips common question preambles and extracts the
     *       place name after "in" / "for" (e.g. "New Orleans" from "weather today in New Orleans?")</li>
     *   <li>Everything else — returns the prompt as-is; the downstream server can
     *       parse it if it understands natural language</li>
     * </ul>
     */
    private static String extractParamValue(String paramName, String prompt) {
        if ("location".equalsIgnoreCase(paramName)) {
            return extractLocation(prompt);
        }
        return prompt;
    }

    /**
     * Extracts a place name from a natural-language weather/location query.
     * Handles patterns like:
     * <ul>
     *   <li>"what is the weather today in New Orleans?"  → "New Orleans"</li>
     *   <li>"weather in Paris"                           → "Paris"</li>
     *   <li>"forecast for Sydney, Australia"             → "Sydney, Australia"</li>
     *   <li>"temperature in New York this week"          → "New York"</li>
     * </ul>
     */
    private static String extractLocation(String prompt) {
        // Strip trailing punctuation and commas.
        // Commas are included because slash-command inline argument parsing splits
        // "Tampa, FL" on the space and passes "Tampa," as the location token —
        // stripping the trailing comma recovers the city name cleanly.
        String clean = prompt.replaceAll("[?!.,]+$", "").strip();

        // Strip the "Use toolname: " prefix produced by the default buildPromptMessage
        // when a tool is invoked directly via MCP prompt slash command.
        // e.g. "Use get_weather_forecast: Tampa, FL" → "Tampa, FL"
        clean = clean.replaceAll("(?i)^Use [\\w_]+:\\s*", "");

        // If the prompt spans multiple lines (e.g. buildPromptMessage text and
        // <command-args> both present), use only the first non-empty line.
        // This prevents the lazy regex from failing to reach $ across the newline
        // and stops the fallback from returning both lines concatenated.
        int nl = clean.indexOf('\n');
        if (nl >= 0) {
            String firstLine = clean.substring(0, nl).strip();
            if (!firstLine.isEmpty()) clean = firstLine;
        }

        // Match "... in <location>" or "... for <location>"
        // Capture up to but not including trailing time qualifiers like "today", "this week"
        // [\w \t,'-] uses literal space + tab instead of \s to prevent the lazy
        // quantifier from spanning a newline when buildPromptMessage text and
        // <command-args> content appear on separate lines in the same prompt.
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(?i)\\b(?:in|for)\\s+([A-Z][\\w \\t,'-]+?)(?:\\s+(?:today|tonight|this\\s+\\w+|tomorrow|next\\s+\\w+))?$")
                .matcher(clean);
        if (m.find()) {
            return m.group(1).replaceAll(",+$", "").strip();
        }

        // Fallback: strip common question preambles
        String stripped = clean
                .replaceAll("(?i)^(what(?:'s| is) the |how is the |is it going to |will it )", "")
                .replaceAll("(?i)^(weather|forecast|temperature|rain|snow|climate)\\s+(today\\s+|tonight\\s+)?", "")
                .replaceAll("(?i)^(in|for)\\s+", "")
                .strip();

        return stripped.isEmpty() ? prompt : stripped;
    }

    private static String extractCodeBlock(String prompt) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("```(?:\\w+)?\\n?(.*?)```", java.util.regex.Pattern.DOTALL).matcher(prompt);
        return m.find() ? m.group(1).strip() : prompt;
    }

    private static String extractPath(String prompt) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("([/~][\\w./~-]{4,})").matcher(prompt);
        return m.find() ? m.group(1) : prompt;
    }
}
