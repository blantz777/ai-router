package com.lantz.airouter.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.lantz.airouter.tools.ClusterToolDefinition;
import com.lantz.airouter.utils.ToolMode;
import dev.langchain4j.agent.tool.P;
import java.util.*;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * Configuration for tool post-processing and universal enable/disable.
 *
 * <p>Owns the narration tool set and the {@link #filterTools} hook that downstream code calls after
 * the raw external/plugin {@link ClusterToolDefinition} list is assembled from {@code LocalConfig}
 * — narration flags and usage-mode overrides only, not disabling (see below). Additional filtering,
 * enrichment, or reordering of external tools belongs here.
 *
 * <p>{@link #isDisabled(String)}, backed by {@code tools.disabled-names[*]}, is checked separately
 * by {@link com.lantz.airouter.utils.ClusterMcpTools} against the fully assembled tool list — every
 * source (internal router tools, {@code activate_skill}, external MCP servers, and plugins) — so a
 * tool can be turned off by name regardless of where it came from.
 */
@Configuration
@ConfigurationProperties(prefix = "tools")
public class ToolConfig {

  /** Required by Spring. */
  public ToolConfig() {}

  /** Tool names whose results should be narrated by an LLM before being returned to the client. */
  private static final Set<String> NARRATION_TOOLS_LIST = Set.of("get_weather_forecast");

  /** Overrides the {@link ToolMode} for specific external tools. */
  private static final Map<String, ToolMode> TOOL_MODE_MAP =
      Map.of(
          //          "get_weather_forecast", ToolMode.MCP
          );

  /**
   * Name prefixes treated as read-only — external tools matching one of these are exempt from
   * {@link #filterTools}'s default confirmation requirement. Every other external tool name is
   * assumed to potentially mutate remote state and requires confirmation by default; this list is
   * deliberately an allow-list (deny-by-default) rather than an enumeration of mutating verbs,
   * since a new external MCP server can add tools this app has never seen before.
   */
  private static final Set<String> READ_ONLY_PREFIXES =
      Set.of("list_", "get_", "search_", "fetch_");

  /** Tool names excluded regardless of source, bound from {@code tools.disabled-names[*]}. */
  private List<String> disabledNames = new ArrayList<>();

  private List<ClusterToolDefinition> externalTools;

  /**
   * Returns the individually disabled tool names.
   *
   * @return the disabled-name list; never {@code null}
   */
  public List<String> getDisabledNames() {
    return disabledNames;
  }

  /**
   * Sets the individually disabled tool names.
   *
   * @param disabledNames the disabled-name list
   */
  public void setDisabledNames(final List<String> disabledNames) {
    this.disabledNames = disabledNames == null ? new ArrayList<>() : disabledNames;
  }

  /**
   * Returns {@code true} if the named tool should be excluded from every assembled tool list
   * (internal, {@code activate_skill}, external, plugin), regardless of source.
   *
   * @param toolName the tool name to check
   * @return {@code true} if disabled
   */
  public boolean isDisabled(final String toolName) {
    return disabledNames.contains(toolName);
  }

  /**
   * Post-processes the assembled list of external/plugin {@link ClusterToolDefinition}s.
   *
   * <ul>
   *   <li>Tools in {@link #NARRATION_TOOLS_LIST} have {@code needsNarration} set to {@code true}.
   *   <li>Tools in {@link #TOOL_MODE_MAP} have their {@code usage} overridden to the mapped value.
   *   <li>Every tool not matching a {@link #READ_ONLY_PREFIXES} prefix has {@code
   *       requiresConfirmation} set to {@code true} — every tool here comes from an external MCP
   *       server or plugin this app doesn't control, so a matched call is held for user
   *       confirmation before {@code KeywordToolDispatcher} auto-executes it, unless it looks
   *       read-only.
   *   <li>Tools whose final {@code usage} is {@link ToolMode#NONE} are removed (defensive — none of
   *       the current mappings produce this; on/off is normally handled by {@link
   *       #isDisabled(String)} instead).
   *   <li>Future usage: The description may be replaced here, or appended, if matching not working
   *       as desired
   *   <li>Also Future: A tool may have its name rewritten if conflicts are found with multiple
   *       servers
   * </ul>
   *
   * @param tools the raw external/plugin tool list built from {@code
   *     LocalConfig.allToolDefinitions()}
   * @return the processed list
   */
  public List<ClusterToolDefinition> filterTools(final List<ClusterToolDefinition> tools) {
    externalTools = tools;
    final List<ClusterToolDefinition> result = new ArrayList<>();
    for (ClusterToolDefinition tool : tools) {
      ClusterToolDefinition current = tool;
      if (NARRATION_TOOLS_LIST.contains(current.name())) {
        current = current.withNarration(true);
      }
      final ToolMode overrideMode = TOOL_MODE_MAP.get(current.name());
      if (overrideMode != null) {
        current = current.withUsage(overrideMode);
      }
      current = current.withConfirmation(!isReadOnly(current.name()));
      if (current.usage() != ToolMode.NONE) {
        result.add(current);
      }
    }
    return result;
  }

  private static boolean isReadOnly(final String toolName) {
    return READ_ONLY_PREFIXES.stream().anyMatch(toolName::startsWith);
  }

  //  @Tool(
  //      "Use this tool whenever the user asks about the weather, temperature, "
  //          + "forecast, or climate conditions for any location. "
  //          + "Returns current conditions plus a 3-day forecast including temperature, "
  //          + "weather description, humidity, and wind speed.")
  String getWeatherForecast(@P("location") String location) throws Exception {
    Optional<ClusterToolDefinition> definition =
        externalTools.stream().filter(t -> "get_weather_forecast".equals(t.name())).findFirst();
    if (definition.isPresent()) {
      final JsonNodeFactory factory = JsonNodeFactory.instance;
      JsonNode args = factory.objectNode().put("location", location);
      ArrayNode result = definition.get().executor().execute(args, null);
      return result.get(0).path("text").asText();
    }
    return ("Weather Forecast not available, missing configuration");
  }
}
