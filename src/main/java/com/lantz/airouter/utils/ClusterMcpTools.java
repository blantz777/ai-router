package com.lantz.airouter.utils;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.lantz.airouter.tools.ClusterToolDefinition;
import com.lantz.airouter.tools.DeepCodeReviewTool;
import com.lantz.airouter.tools.GenerateImageTool;
import com.lantz.airouter.tools.GenerateWithPlanTool;
import com.lantz.airouter.tools.ReviewDirectoryTool;
import com.lantz.airouter.tools.ReviewFileTool;
import com.lantz.airouter.tools.WebSearchTool;
import com.lantz.mcpserver.config.McpToolProvider;
import com.lantz.mcpserver.pojo.ToolDefinition;
import com.lantz.mcpserver.pojo.ToolParameter;
import com.lantz.protocol.interfaces.LocalConfig;
import com.lantz.protocol.interfaces.ProgressContext;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Implements {@link McpToolProvider} for the private AI cluster.
 *
 * <p>Owns:
 *
 * <ul>
 *   <li>The {@link ToolDefinition} list registered with the MCP protocol — tool names,
 *       descriptions, parameter schemas, prompt-detection predicates, and executor lambdas.
 *   <li>All {@link McpToolProvider} overrides: {@link #dispatchToolCall}, {@link
 *       #onToolCallProgress}, {@link #buildPromptMessage}, {@link #mcpServerName}, {@link
 *       #mcpServerVersion}.
 * </ul>
 *
 * <p>Tool implementations live in the individual tool classes under {@code
 * com.lantz.airouter.tools}; this class wires them together via constructor injection and delegates
 * to them in each executor lambda. Prompt-detection predicates are static methods on the respective
 * tool class and referenced here as method references.
 */
@Component
public class ClusterMcpTools implements McpToolProvider {

  private static final Logger log = LoggerFactory.getLogger(ClusterMcpTools.class);

  private final List<ToolDefinition> tools;
  private final LocalConfig localConfig;

  /**
   * Constructs McpTools combining the cluster's own tools with any external tools discovered by
   * {@code ExternalMcpRegistry} from bundled MCP server JARs.
   *
   * @param generateImageTool image generation tool
   * @param deepCodeReviewTool deep code review tool
   * @param reviewFileTool single-file review tool
   * @param reviewDirectoryTool directory-wide review tool
   * @param generateWithPlanTool planner-guided code generation tool
   * @param webSearchTool SearXNG web search tool
   * @param skillRegistry registry of Agent Skills; supplies the {@code activate_skill} tool when
   *     any skills are bundled under {@code src/main/resources/skills/}
   * @param localConfig supplies external tool definitions appended to the internal tool list
   */
  public ClusterMcpTools(
      final GenerateImageTool generateImageTool,
      final DeepCodeReviewTool deepCodeReviewTool,
      final ReviewFileTool reviewFileTool,
      final ReviewDirectoryTool reviewDirectoryTool,
      final GenerateWithPlanTool generateWithPlanTool,
      final WebSearchTool webSearchTool,
      final com.lantz.airouter.skills.SkillRegistry skillRegistry,
      final LocalConfig localConfig) {
    this.localConfig = localConfig;

    // ── Internal cluster tools ─────────────────────────────────────────────
    final List<ToolDefinition> internal =
        List.of(
            ToolDefinition.of(
                "generate_image",
                "Use this tool whenever the user asks you to generate, create, draw, paint, "
                    + "produce, or visualise any image, picture, photo, illustration, artwork, or "
                    + "other visual content. "
                    + "This is the ONLY way to actually produce an image — do NOT describe what an "
                    + "image would look like instead of calling this tool. "
                    + "Generates a PNG image using a local AI image model and returns it inline. "
                    + "Takes 15–90 seconds to complete.",
                List.of(
                    new ToolParameter(
                        "prompt",
                        "A detailed visual description of the image to generate: subject, style, "
                            + "mood, lighting, colours, and composition. More detail produces better results.")),
                GenerateImageTool::isImageRequest,
                (args, key) -> generateImageTool.generateImageContent(arg(args, "prompt"))),
            ToolDefinition.of(
                "deep_code_review",
                "Use this tool whenever the user asks you to review, critique, analyse, or "
                    + "check source code for quality, bugs, or improvements. "
                    + "Passes the code through a Coder agent for improvement suggestions, then "
                    + "through two Critic agents in parallel (Critic 1: correctness and bugs; "
                    + "Critic 2: design quality and security). "
                    + "Returns a structured multi-part report. "
                    + "For reviewing an entire project directory use review_directory instead.",
                List.of(
                    new ToolParameter(
                        "code",
                        "The complete source code to review — paste the full file or the relevant snippet.")),
                DeepCodeReviewTool::isCodeReviewRequest,
                (args, key) -> textContent(deepCodeReviewTool.deepCodeReview(arg(args, "code")))),
            ToolDefinition.of(
                "review_file",
                "Use this tool whenever the user asks you to review, analyse, or check a "
                    + "single source file. "
                    + "Reads the file from the router machine's filesystem and runs the full "
                    + "Coder improvement pass + dual-Critic review pipeline on it. "
                    + "For reviewing an entire project directory use review_directory instead.",
                List.of(
                    new ToolParameter(
                        "path",
                        "Path to the file to review. Must start with one of: / (absolute), "
                            + "./ (relative to working directory), or ~/ (home directory). "
                            + "Examples: /home/user/project/Foo.java, ./src/main/java/Foo.java, ~/project/Foo.java. "
                            + "Pass the path exactly as given by the user without any modification.")),
                ReviewFileTool::isReviewFileRequest,
                (args, key) -> textContent(reviewFileTool.reviewFile(arg(args, "path")))),
            ToolDefinition.of(
                "review_directory",
                "Use this tool whenever the user asks you to review, audit, or analyse all "
                    + "the source code in a project directory. "
                    + "Walks the given directory on the router machine, groups .java files by package, "
                    + "and runs the full Coder + dual-Critic review pipeline on each package. "
                    + "Returns one report section per package. Expect several minutes for a typical project.",
                List.of(
                    new ToolParameter(
                        "path",
                        "Path to the directory to review. Must start with one of: / (absolute), "
                            + "./ (relative to working directory), ~/ (home directory), or pass . alone "
                            + "to review the current working directory. "
                            + "Examples: /home/user/project, ./src/main/java, ~/project, . "
                            + "Pass the path exactly as given by the user without any modification.")),
                ReviewDirectoryTool::isReviewDirectoryRequest,
                (args, key) -> textContent(reviewDirectoryTool.reviewDirectory(arg(args, "path")))),
            ToolDefinition.of(
                "generate_with_plan",
                "Use this tool whenever the user asks you to implement, build, or create a "
                    + "software feature, component, or system. "
                    + "Runs a full multi-agent pipeline: Planner decomposes the requirement into a "
                    + "numbered implementation plan, Coder implements each step, then both Critics "
                    + "review the result in parallel. "
                    + "Returns the plan, the generated code, and both review reports.",
                List.of(
                    new ToolParameter(
                        "description",
                        "The software feature or task to implement, exactly as the user described it.")),
                GenerateWithPlanTool::isGenerateWithPlanRequest,
                (args, key) ->
                    textContent(generateWithPlanTool.generateWithPlan(arg(args, "description")))),
            ToolDefinition.of(
                "web_search",
                "Use this tool to search the web for current information, recent news, or any "
                    + "topic that may be outside the model's training data or knowledge cutoff. "
                    + "Returns the top 5 results from SearXNG (aggregated from Google, Bing, "
                    + "DuckDuckGo, Wikipedia, and Stack Overflow). "
                    + "Use this when asked to search the web, look something up online, or find "
                    + "current news.",
                List.of(new ToolParameter("query", "The search query to look up.")),
                WebSearchTool::isWebSearchRequest,
                (args, key) -> textContent(webSearchTool.search(arg(args, "query")))));

    // ── External tools from auto-discovered MCP servers ───────────────────
    // ExternalMcpRegistry scans classpath:/mcp/*.jar, launches each as a
    // subprocess, calls listTools(), and converts the results to ToolDefinitions.
    // New MCP servers just need their JAR dropped in src/main/resources/mcp/.
    //
    // The MCP protocol carries no needsNarration field, so all externally loaded
    // ToolDefinitions default to false. Apply withNarration(true) to any tool whose
    // result is structured data that benefits from LLM narration before being shown
    // to the user (e.g. a weather report markdown block).
    final java.util.Set<String> narrationTools = java.util.Set.of("get_weather_forecast");
    final List<ToolDefinition> external =
        localConfig.allToolDefinitions().stream()
            .map(t -> narrationTools.contains(t.name()) ? ClusterToolDefinition.from(t, true) : t)
            .toList();
    log.info(
        "McpTools: {} internal tool(s), {} external tool(s) from LocalConfig",
        internal.size(),
        external.size());

    final List<ToolDefinition> all = new java.util.ArrayList<>(internal);
    // ── Agent Skills ───────────────────────────────────────────────────────
    // When skills are bundled under src/main/resources/skills/, expose an activate_skill tool so
    // the model can load a skill's full instructions on demand (the catalogue of available skills
    // is injected into the system prompt by ClusterConfig.getSystemMessage()).
    if (!skillRegistry.isEmpty()) {
      all.add(
          ToolDefinition.of(
              "activate_skill",
              "Loads the full step-by-step instructions for one of the available skills listed in "
                  + "the system prompt. Call this with the skill's name BEFORE attempting a task "
                  + "that matches a skill, then follow the returned instructions.",
              List.of(
                  new ToolParameter(
                      "skill_name", "The exact name of the skill to activate (as listed).")),
              p -> p != null && p.toLowerCase(java.util.Locale.ROOT).contains("skill"),
              (args, key) -> textContent(skillRegistry.activate(arg(args, "skill_name")))));
    }
    all.addAll(external);
    this.tools = java.util.Collections.unmodifiableList(all);

    // Evict any stale cache entry for this class so the FIRST call to getToolInfo()
    // always builds from the just-constructed tool list.
    McpToolProvider.TOOL_CATALOG_CACHE.remove(this.getClass());
    log.info(
        "McpTools: tool catalog ready — {} tool(s): {}",
        this.tools.size(),
        this.tools.stream().map(ToolDefinition::name).toList());
  }

  @Override
  public List<ToolDefinition> toolDefinitions() {
    return tools;
  }

  /**
   * Wires the SSE progress sink into {@link ProgressContext} so that tool implementations emit
   * {@code notifications/progress} SSE events back to Claude Code while running. Called with {@code
   * null} to clear the sink after the tool call completes.
   */
  @Override
  public void onToolCallProgress(final java.util.function.Consumer<String> sink) {
    if (sink != null) ProgressContext.set(sink);
    else ProgressContext.clear();
  }

  /**
   * Overrides the default dispatch to install a log-based progress sink on the MCP HTTP path (where
   * no SSE streaming consumer is present). Ensures that {@link ProgressContext#get()} in tool
   * implementations always produces visible output rather than silently discarding progress
   * messages.
   *
   * <p>If the Ollama streaming path already set a real SSE sink via {@link #onToolCallProgress},
   * this method leaves it untouched.
   */
  @Override
  public ArrayNode dispatchToolCall(
      final String toolName, final JsonNode args, final String memoryKey) throws Exception {
    boolean installedLogSink = false;
    if (!ProgressContext.isSet()) {
      ProgressContext.set(msg -> log.info("MCP progress [{}]: {}", toolName, msg));
      installedLogSink = true;
    }
    try {
      return McpToolProvider.super.dispatchToolCall(toolName, args, memoryKey);
    } finally {
      if (installedLogSink) ProgressContext.clear();
    }
  }

  /**
   * Produces the user message injected into the conversation when a prompt slash command is invoked
   * (e.g. {@code /mcp__private-cluster__generate_image}).
   */
  @Override
  public String buildPromptMessage(
      final ToolDefinition tool, final com.fasterxml.jackson.databind.JsonNode args) {
    return switch (tool.name()) {
      case "generate_image" -> "Please generate an image: " + args.path("prompt").asText();
      case "deep_code_review" ->
          "Please review this code:\n```\n" + args.path("code").asText() + "\n```";
      case "generate_with_plan" ->
          "Please generate with a plan: " + args.path("description").asText();
      case "review_file" -> "Please review file: " + args.path("path").asText();
      case "review_directory" -> "Please review directory: " + args.path("path").asText();
      case "web_search" -> "Please search the web for: " + args.path("query").asText();
      default -> {
        final String external = localConfig.buildPromptMessage(tool, args);
        yield external != null ? external : McpToolProvider.super.buildPromptMessage(tool, args);
      }
    };
  }

  @Value("${mcp.server.name:private-cluster}")
  private String mcpServerName;

  @Value("${mcp.server.version:1.0.0}")
  private String mcpServerVersion;

  @Override
  public String mcpServerName() {
    return mcpServerName;
  }

  @Override
  public String mcpServerVersion() {
    return mcpServerVersion;
  }

  // ── Private helpers ───────────────────────────────────────────────────────

  private static String arg(final JsonNode arguments, final String name) {
    final String value = arguments.path(name).asText("").strip();
    if (value.isEmpty()) throw new IllegalArgumentException("'" + name + "' argument is required");
    return value;
  }

  private static ArrayNode textContent(final String text) {
    return JsonNodeFactory.instance
        .arrayNode()
        .add(JsonNodeFactory.instance.objectNode().put("type", "text").put("text", text));
  }
}
