package com.lantz.airouter.utils;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.lantz.airouter.config.ExternalMcpConfig;
import com.lantz.airouter.tools.ClusterToolDefinition;
import com.lantz.airouter.tools.RouterTool;
import com.lantz.mcpserver.config.McpToolProvider;
import com.lantz.mcpserver.pojo.ToolDefinition;
import com.lantz.mcpserver.pojo.ToolParameter;
import com.lantz.protocol.interfaces.LocalConfig;
import com.lantz.protocol.interfaces.ProgressContext;
import java.util.List;
import lombok.Getter;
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
 * <p>Internal tool implementations live in the individual tool classes under {@code
 * com.lantz.airouter.tools}, each implementing {@link RouterTool}. Spring auto-discovers them via
 * {@code List<RouterTool>} constructor injection and {@code @Order} controls the registration
 * order. External tools come from {@link LocalConfig#allToolDefinitions()}.
 */
@Component
public class ClusterMcpTools implements McpToolProvider {

  private static final Logger log = LoggerFactory.getLogger(ClusterMcpTools.class);

  @Getter private final List<ClusterToolDefinition> tools;
  private final List<ClusterToolDefinition> llmTools;
  private final LocalConfig localConfig;

  /**
   * Constructs McpTools combining the cluster's own tools with any external tools discovered by
   * {@code ExternalMcpRegistry} from bundled MCP server JARs.
   *
   * @param routerTools all {@link RouterTool} beans in {@code @Order} order (Spring auto-collects)
   * @param skillRegistry registry of Agent Skills; supplies the {@code activate_skill} tool when
   *     any skills are bundled under {@code src/main/resources/skills/}
   * @param localConfig supplies external tool definitions appended to the internal tool list
   * @param externalMcpConfig post-processing hook for assembled external tool lists
   */
  @SuppressWarnings("PMD.AssignmentToNonFinalStatic")
  public ClusterMcpTools(
      final List<RouterTool> routerTools,
      final com.lantz.airouter.skills.SkillRegistry skillRegistry,
      final LocalConfig localConfig,
      final ExternalMcpConfig externalMcpConfig) {
    this.localConfig = localConfig;

    // ── LLM-callable tools (passed to LangChain4j agents) ─────────────────
    // RouterTool instances whose usage is LLM or BOTH have @Tool-annotated methods and are
    // passed to AiServices.builder so the model can call them via LangChain4j tool-use.
    final List<ClusterToolDefinition> llmToolList = new java.util.ArrayList<>();
    routerTools.stream()
        .filter(t -> t.usage() == ToolMode.LLM || t.usage() == ToolMode.BOTH)
        .forEach(t -> llmToolList.add(t.toClusterToolDefinition()));

    // ── Internal cluster tools ─────────────────────────────────────────────
    final List<ClusterToolDefinition> internal =
        routerTools.stream()
            .filter(t -> t.usage() == ToolMode.MCP || t.usage() == ToolMode.BOTH)
            .map(RouterTool::toClusterToolDefinition)
            .toList();

    // ── External tools from auto-discovered MCP servers ───────────────────
    // ExternalMcpRegistry scans classpath:/mcp/*.jar, launches each as a
    // subprocess, calls listTools(), and converts the results to ToolDefinitions.
    // New MCP servers just need their JAR dropped in src/main/resources/mcp/.
    List<ClusterToolDefinition> externalTools =
        localConfig.allToolDefinitions().stream().map(ClusterToolDefinition::from).toList();

    final List<ClusterToolDefinition> external = externalMcpConfig.filterTools(externalTools);

    final List<ClusterToolDefinition> all = new java.util.ArrayList<>(internal);
    // ── Agent Skills ───────────────────────────────────────────────────────
    // When skills are bundled under src/main/resources/skills/, expose an activate_skill tool so
    // the model can load a skill's full instructions on demand (the catalogue of available skills
    // is injected into the system prompt by ClusterConfig.getSystemMessage()).
    if (!skillRegistry.isEmpty()) {
      all.add(
          new ClusterToolDefinition(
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
    log.info(
        "Tools: {} internal tool(s), {} external tool(s) from LocalConfig",
        internal.size() + llmToolList.size(),
        external.size());

    all.addAll(
        external.stream()
            .filter(t -> t.usage() == ToolMode.MCP || t.usage() == ToolMode.BOTH)
            .toList());
    llmToolList.addAll(
        external.stream()
            .filter(t -> t.usage() == ToolMode.LLM || t.usage() == ToolMode.BOTH)
            .toList());
    this.tools = java.util.Collections.unmodifiableList(all);
    this.llmTools = java.util.Collections.unmodifiableList(llmToolList);

    // Evict any stale cache entry for this class so the FIRST call to getToolInfo()
    // always builds from the just-constructed tool list.
    McpToolProvider.TOOL_CATALOG_CACHE.remove(this.getClass());
    log.info(
        "McpTools: tool catalog ready — {} tool(s): {}",
        this.tools.size(),
        this.tools.stream().map(ToolDefinition::name).toList());
    log.info(
        "LLMTools: tool catalog ready — {} tool(s): {}",
        this.llmTools.size(),
        this.llmTools.stream().map(ClusterToolDefinition::name).toList());
  }

  @Override
  @SuppressWarnings("unchecked")
  public List<ToolDefinition> toolDefinitions() {
    return (List<ToolDefinition>) (List<?>) tools;
  }

  /**
   * Returns the tool bean instances that LangChain4j agents can call directly via tool-use.
   *
   * <p>Includes every {@link RouterTool} whose {@code usage()} is {@link ToolMode#LLM} or {@link
   * ToolMode#BOTH}. Pass this list to {@code AiServices.builder(...).tools(...)} when wiring agents
   * that should have direct model-invocable tools (e.g. web search from {@code StrongAgent}).
   *
   * @return unmodifiable list of tool bean instances; empty if no tools are configured for LLM use
   */
  public List<ClusterToolDefinition> llmTools() {
    return llmTools;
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

  /**
   * Extracts a required string argument from a tool-call argument node.
   *
   * @param arguments the JSON object containing the tool's arguments
   * @param name the argument name to extract
   * @return the argument value, stripped of leading/trailing whitespace
   * @throws IllegalArgumentException if the argument is absent or blank
   */
  public static String arg(final JsonNode arguments, final String name) {
    final String value = arguments.path(name).asText("").strip();
    if (value.isEmpty()) throw new IllegalArgumentException("'" + name + "' argument is required");
    return value;
  }

  /**
   * Wraps a plain text string in a single-element MCP content array.
   *
   * @param text the text to wrap
   * @return an {@link ArrayNode} containing one {@code {type:"text", text:…}} object
   */
  public static ArrayNode textContent(final String text) {
    return JsonNodeFactory.instance
        .arrayNode()
        .add(JsonNodeFactory.instance.objectNode().put("type", "text").put("text", text));
  }
}
