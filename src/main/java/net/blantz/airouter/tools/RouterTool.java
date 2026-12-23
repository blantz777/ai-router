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

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import net.blantz.airouter.utils.ToolMode;
import net.blantz.mcp.api.ToolExecutor;
import net.blantz.mcp.api.ToolParameter;

/**
 * Marker interface for cluster MCP tools.
 *
 * <p>Each implementation declares its name, description, parameters, matcher predicate, and
 * executor. Spring discovers all {@code RouterTool} beans and registers them via {@link
 * net.blantz.airouter.tools.ClusterMcpTools}.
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
