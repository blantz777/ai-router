package com.lantz.airouter.tools;

import com.lantz.airouter.utils.ToolMode;
import com.lantz.mcpserver.ToolExecutor;
import com.lantz.mcpserver.pojo.ToolParameter;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

/**
 * Marker interface for cluster MCP tools.
 *
 * <p>Each implementation declares its name, description, parameters, matcher predicate, and
 * executor. Spring discovers all {@code RouterTool} beans and registers them via {@link
 * com.lantz.airouter.utils.ClusterMcpTools}.
 */
public interface RouterTool {
  /**
   * Custom display name for the tool.
   *
   * @return a name; never blank or consisting solely of whitespace
   */
  String name();

  /**
   * Description of the tool, used in deciding whether to choose it.
   *
   * @return a descriptive name; never blank or consisting solely of whitespace
   */
  String description();

  /**
   * Returns a predicate that identifies prompts this tool should handle.
   *
   * @return predicate returning {@code true} when the tool should be invoked for a given prompt
   */
  Predicate<String> matcher();

  /**
   * Returns the ordered list of parameters accepted by this tool's executor.
   *
   * @return parameter list; defaults to empty
   */
  default List<ToolParameter> parameters() {
    return new ArrayList<>();
  }

  /**
   * Returns the executor that carries out this tool's work.
   *
   * @return the tool executor; must not be {@code null}
   */
  ToolExecutor executor();

  /**
   * Returns {@code true} if the tool's result should be narrated by an LLM before returning to the
   * client.
   *
   * @return {@code false} by default
   */
  default boolean needsNarration() {
    return false;
  }

  /**
   * Returns the dispatch paths this tool participates in.
   *
   * @return {@link ToolMode#MCP} by default
   */
  default ToolMode usage() {
    return ToolMode.MCP;
  }

  /**
   * Returns a tag identifying where this tool came from.
   *
   * @return {@code "internal"} by default
   */
  default String source() {
    return "internal";
  }

  /**
   * Converts this tool into a {@link ClusterToolDefinition} for registration with the MCP tool
   * provider.
   *
   * @return a new {@link ClusterToolDefinition} built from this tool's fields
   */
  default ClusterToolDefinition toClusterToolDefinition() {
    return new ClusterToolDefinition(
        name(),
        description(),
        parameters(),
        matcher(),
        executor(),
        needsNarration(),
        usage(),
        source());
  }
}
