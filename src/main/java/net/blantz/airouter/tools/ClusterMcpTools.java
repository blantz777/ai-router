/*
 * Copyright (C) 2026 Brian Lantz
 *
 * This program is free software: you can redistribute it and/or modify it under
 * the terms of the GNU General Public License as published by the Free Software
 * Foundation, either version 3 of the License, or (at your option) any later
 * version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY
 * WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A
 * PARTICULAR PURPOSE. See the GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License along with
 * this program. If not, see <https://www.gnu.org/licenses/>.
 */
package net.blantz.airouter.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.service.tool.ToolExecutor;
import java.util.List;
import java.util.Map;
import lombok.Getter;
import net.blantz.airouter.config.LocalConfig;
import net.blantz.airouter.metrics.RouterMeters;
import net.blantz.airouter.metrics.Spans;
import net.blantz.airouter.utils.ProgressContext;
import net.blantz.airouter.utils.ToolMode;
import net.blantz.mcp.api.ToolDefinition;
import net.blantz.mcp.api.ToolParameter;
import net.blantz.mcpserver.config.McpToolProvider;
import org.jspecify.annotations.Nullable;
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
 * net.blantz.airouter.tools}, each implementing {@link RouterTool}. Spring auto-discovers them via
 * {@code List<RouterTool>} constructor injection and {@code @Order} controls the registration
 * order. External tools come from {@link LocalConfig#allToolDefinitions()}.
 */
@Component
public class ClusterMcpTools implements McpToolProvider {

  private static final Logger log = LoggerFactory.getLogger(ClusterMcpTools.class);

  @Getter private volatile List<ClusterToolDefinition> tools;
  private volatile Map<ToolSpecification, ToolExecutor> llmTools;
  private volatile net.blantz.airouter.memory.PendingToolCallStore pending;
  private volatile net.blantz.airouter.memory.SessionMemoryStore memory;
  private final LocalConfig localConfig;
  private final List<RouterTool> routerTools;
  private final net.blantz.airouter.skills.SkillRegistry skillRegistry;
  private final ToolConfig toolConfig;
  private final Object refreshLock = new Object();

  /**
   * Constructs McpTools combining the cluster's own tools with any external tools discovered by
   * {@code ExternalMcpRegistry} from bundled MCP server JARs.
   *
   * @param routerTools all {@link RouterTool} beans in {@code @Order} order (Spring auto-collects)
   * @param skillRegistry registry of Agent Skills; supplies the {@code activate_skill} tool when
   *     any skills are bundled under {@code src/main/resources/skills/}
   * @param localConfig supplies external tool definitions appended to the internal tool list
   * @param toolConfig post-processing hook for assembled external tool lists, and the universal
   *     {@code tools.disabled-names[*]} exclusion applied to the fully assembled tool list below
   */
  @SuppressWarnings("PMD.AssignmentToNonFinalStatic")
  public ClusterMcpTools(
      final List<RouterTool> routerTools,
      final net.blantz.airouter.skills.SkillRegistry skillRegistry,
      final LocalConfig localConfig,
      final ToolConfig toolConfig) {
    this.localConfig = localConfig;
    this.routerTools = routerTools;
    this.skillRegistry = skillRegistry;
    this.toolConfig = toolConfig;
    rebuild();
  }

  /**
   * (Re)builds the tool lists from the current sources: router tools, skills, and the external MCP
   * servers and plugins {@link LocalConfig#allToolDefinitions()} reports. Runs at construction and
   * again when an MCP server that was unreachable at startup connects ({@code McpToolRefresher}),
   * so its tools reach keyword dispatch and {@code /mcp}. Agents built at startup keep the LLM
   * tools they were given.
   */
  public final void refresh() {
    synchronized (refreshLock) {
      rebuild();
    }
  }

  private void rebuild() {

    // ── LLM-callable tools (passed to LangChain4j agents) ─────────────────
    // RouterTool instances whose usage is LLM or BOTH are collected here, then converted by
    // LlmToolAdapter (below) into the ToolSpecification/ToolExecutor pairs AiServices.tools(Map)
    // expects, so any agent can call them via LangChain4j tool-use.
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

    final List<ClusterToolDefinition> external = toolConfig.filterTools(externalTools);

    final List<ClusterToolDefinition> all = new java.util.ArrayList<>(internal);
    // ── Agent Skills ───────────────────────────────────────────────────────
    // When skills are bundled under src/main/resources/skills/, expose an activate_skill tool so
    // the model can load a skill's full instructions on demand. The system prompt no longer lists
    // the skills, so the tool description names them.
    if (!skillRegistry.isEmpty()) {
      final String skillNames =
          skillRegistry.skills().stream()
              .map(net.blantz.airouter.skills.override.Skill::name)
              .collect(java.util.stream.Collectors.joining(", "));
      all.add(
          new ClusterToolDefinition(
              "activate_skill",
              "Loads the full step-by-step instructions for one of the available skills ("
                  + skillNames
                  + "). Call this with the skill's name BEFORE attempting a task that matches a "
                  + "skill, then follow the returned instructions.",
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

    // ── Universal disable-by-name ──────────────────────────────────────────
    // Applied last, across every source above (internal, activate_skill, external, plugin) —
    // tools.disabled-names[*] can turn off any tool by name regardless of where it came from.
    final List<ClusterToolDefinition> filteredAll =
        all.stream().filter(t -> !toolConfig.isDisabled(t.name())).toList();
    final List<ClusterToolDefinition> filteredLlmTools =
        llmToolList.stream().filter(t -> !toolConfig.isDisabled(t.name())).toList();

    this.tools = java.util.Collections.unmodifiableList(filteredAll);
    this.llmTools =
        java.util.Collections.unmodifiableMap(
            LlmToolAdapter.toLangChain4jTools(filteredLlmTools, this::hold, this::conversation));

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
        this.llmTools.keySet().stream().map(ToolSpecification::name).toList());
  }

  /**
   * Sets where an LLM tool call that needs the user's confirmation waits for it (Ai-router#9).
   *
   * @param pending the session's pending-call store, which {@code KeywordToolDispatcher} resolves
   */
  @org.springframework.beans.factory.annotation.Autowired(required = false)
  public void setPendingToolCalls(final net.blantz.airouter.memory.PendingToolCallStore pending) {
    this.pending = pending;
  }

  /**
   * Sets where a session's messages are read when an LLM tool call is checked ({@link
   * OutboundGuard}, Ai-router#33).
   *
   * @param memory the shared session memory the agents write to
   */
  @org.springframework.beans.factory.annotation.Autowired(required = false)
  public void setSessionMemory(final net.blantz.airouter.memory.SessionMemoryStore memory) {
    this.memory = memory;
  }

  // The session's messages; none without a store (tests), so OutboundGuard holds every fetch.
  private java.util.List<dev.langchain4j.data.message.ChatMessage> conversation(final String sid) {
    return memory == null ? java.util.List.of() : memory.getMessages(sid);
  }

  // Parks an LLM tool call; with no store (tests, a stripped context) it can't wait, so it fails.
  private void hold(
      final String sid,
      final String toolName,
      final com.fasterxml.jackson.databind.node.ObjectNode args) {
    if (pending == null) {
      throw new IllegalStateException("nowhere to hold '" + toolName + "' for confirmation");
    }
    pending.put(sid, toolName, args);
  }

  @Override
  @SuppressWarnings("unchecked")
  public List<ToolDefinition> toolDefinitions() {
    return (List<ToolDefinition>) (List<?>) tools;
  }

  /**
   * Returns the LangChain4j-ready tool specifications and executors that any agent can call
   * directly via tool-use.
   *
   * <p>Includes every {@link RouterTool} whose {@code usage()} is {@link ToolMode#LLM} or {@link
   * ToolMode#BOTH}, converted by {@link LlmToolAdapter} from this class's own {@link
   * ClusterToolDefinition}s (name, description, parameters, executor) into the {@link
   * ToolSpecification}/{@link ToolExecutor} pairs LangChain4j's {@code AiServices.tools(Map)}
   * expects — passing raw {@code ClusterToolDefinition}s directly does nothing, since LangChain4j
   * only recognizes {@code @Tool}-annotated methods or this map form. Pass the result straight to
   * {@code AiServices.builder(...).tools(...)} when wiring an agent that should have direct
   * model-invocable tools (e.g. web search from {@code StrongAgent}).
   *
   * @return unmodifiable map from tool specification to executor; empty if no tools are configured
   *     for LLM use
   */
  public Map<ToolSpecification, ToolExecutor> llmTools() {
    return llmTools;
  }

  /**
   * Wires the SSE progress sink into {@link ProgressContext} so that tool implementations emit
   * {@code notifications/progress} SSE events back to Claude Code while running. Called with {@code
   * null} to clear the sink after the tool call completes.
   */
  @Override
  public void onToolCallProgress(final java.util.function.@Nullable Consumer<String> sink) {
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
    final long start = System.nanoTime();
    boolean ok = false;
    final String server = serverOf(toolName);
    try (Spans.OpenSpan span = Spans.open("tool.call", "tool", toolName, "server", server)) {
      try {
        final ArrayNode out = McpToolProvider.super.dispatchToolCall(toolName, args, memoryKey);
        ok = true;
        return out;
      } catch (Exception e) {
        span.error(e);
        throw e;
      } finally {
        if (installedLogSink) ProgressContext.clear();
        RouterMeters.tool(toolName, server, ok, System.nanoTime() - start);
      }
    }
  }

  /** The MCP server a tool comes from ({@code internal} for the router's own), for its metrics. */
  @Nullable String serverOf(final String toolName) {
    return toolDefinitions().stream()
        .filter(d -> d.name().equals(toolName))
        .map(ToolDefinition::source)
        .findFirst()
        .orElse(null);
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
      case "web_search" -> "Please search the web for: " + args.path("query").asText();
      case "fetch_page" -> "Please fetch and read this page: " + args.path("url").asText();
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
