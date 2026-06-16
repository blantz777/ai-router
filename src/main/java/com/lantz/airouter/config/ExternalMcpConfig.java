package com.lantz.airouter.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.lantz.airouter.tools.ClusterToolDefinition;
import com.lantz.airouter.utils.ClusterMcpTools;
import com.lantz.airouter.utils.ToolMode;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import java.util.*;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Configuration;

/**
 * Configuration for external MCP tool post-processing.
 *
 * <p>Owns the narration tool set and the {@link #filterTools} hook that downstream code calls after
 * the raw external {@link ClusterToolDefinition} list is assembled from {@code LocalConfig}.
 * Additional filtering, enrichment, or reordering of external tools belongs here.
 */
@Configuration
public class ExternalMcpConfig {

  private static final Logger log = LoggerFactory.getLogger(ExternalMcpConfig.class);

  /** Tool names whose results should be narrated by an LLM before being returned to the client. */
  private static final Set<String> NARRATION_TOOLS_LIST = Set.of("get_weather_forecast");

  /** Overrides the {@link ToolMode} for specific external tools. {@link ToolMode#NONE} disables. */
  private static final Map<String, ToolMode> TOOL_MODE_MAP =
      Map.of(
          "hello_world", ToolMode.NONE,
          "get_weather_forecast", ToolMode.MCP);

  /**
   * Post-processes the assembled list of external {@link ClusterToolDefinition}s.
   *
   * <ul>
   *   <li>Tools in {@link #NARRATION_TOOLS_LIST} have {@code needsNarration} set to {@code true}.
   *   <li>Tools in {@link #TOOL_MODE_MAP} have their {@code usage} overridden to the mapped value.
   *   <li>Tools whose final {@code usage} is {@link ToolMode#NONE} are removed.
   *   <li>Future usage: The description may be replaced here, or appended, if matching not working
   *       as desired
   *   <li>Also Future: A tool may have it's name rewritten if conflicts are found with multiple
   *       servers
   * </ul>
   *
   * @param tools the raw external tool list built from {@code LocalConfig.allToolDefinitions()}
   * @return the processed list
   */
  public List<ClusterToolDefinition> filterTools(final List<ClusterToolDefinition> tools) {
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
      if (current.usage() != ToolMode.NONE) {
        result.add(current);
      }
    }
    return result;
  }

//  @Tool(
//      "Use this tool whenever the user asks about the weather, temperature, "
//          + "forecast, or climate conditions for any location. "
//          + "Returns current conditions plus a 3-day forecast including temperature, "
//          + "weather description, humidity, and wind speed.")
  String get_weather_forecast(@P("location") String location) throws Exception {
    log.info("Got here");
    ClusterToolDefinition definition =
        ClusterMcpTools.getExternalTools().stream()
            .filter(t -> t.name().equals("get_weather_forecast"))
            .findFirst()
            .get();
    final JsonNodeFactory factory = JsonNodeFactory.instance;
    JsonNode args = factory.objectNode().put("location", location);
    ArrayNode result = definition.executor().execute(args, null);
    return result.get(0).path("text").asText();
  }
}
