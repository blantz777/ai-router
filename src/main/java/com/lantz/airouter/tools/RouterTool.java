package com.lantz.airouter.tools;

import com.lantz.airouter.utils.ToolMode;
import com.lantz.mcpserver.ToolExecutor;
import com.lantz.mcpserver.pojo.ToolDefinition;
import com.lantz.mcpserver.pojo.ToolParameter;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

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

  Predicate<String> matcher();

  default List<ToolParameter> parameters() {
    return new ArrayList<>();
  }

  ToolExecutor executor();

  default boolean needsNarration() {
    return false;
  }

  default ToolMode usage() {
    return ToolMode.MCP;
  }

  default String source() {
    return "internal";
  }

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

  default ToolDefinition toToolDefinition() {
    return new ToolDefinition(name(), description(), parameters(), matcher(), executor());
  }

  static List<ToolDefinition> toToolDefinitions(List<RouterTool> tools) {
    return tools.stream().map(RouterTool::toToolDefinition).toList();
  }

  static List<ClusterToolDefinition> toClusterToolDefinitions(List<RouterTool> tools) {
    return tools.stream()
            .map(RouterTool::toClusterToolDefinition)
            .toList();
  }
}
