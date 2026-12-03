package com.lantz.airouter.tools;

import static org.junit.jupiter.api.Assertions.*;

import com.lantz.airouter.utils.ToolMode;
import com.lantz.mcp.api.ToolExecutor;
import com.lantz.mcp.api.ToolParameter;
import java.util.List;
import java.util.function.Predicate;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("RouterTool")
class RouterToolTest {

  private static RouterTool minimal(
      final String name, final String description, final ToolExecutor executor) {
    return new RouterTool() {
      @Override
      public String name() {
        return name;
      }

      @Override
      public String description() {
        return description;
      }

      @Override
      public Predicate<String> matcher() {
        return s -> s.contains("test");
      }

      @Override
      public ToolExecutor executor() {
        return executor;
      }
    };
  }

  @Test
  @DisplayName("default parameters() returns empty list")
  void defaultParameters() {
    RouterTool tool = minimal("t", "d", (args, key) -> null);
    List<ToolParameter> params = tool.parameters();
    assertTrue(params.isEmpty());
    params.add(new ToolParameter("x", "mutable"));
    assertEquals(1, params.size());
  }

  @Test
  @DisplayName("default needsNarration() returns false")
  void defaultNeedsNarration() {
    assertFalse(minimal("t", "d", (args, key) -> null).needsNarration());
  }

  @Test
  @DisplayName("default usage() returns ToolMode.MCP")
  void defaultUsage() {
    assertEquals(ToolMode.MCP, minimal("t", "d", (args, key) -> null).usage());
  }

  @Test
  @DisplayName("default source() returns internal")
  void defaultSource() {
    assertEquals("internal", minimal("t", "d", (args, key) -> null).source());
  }

  @Test
  @DisplayName("toClusterToolDefinition builds ClusterToolDefinition from all fields")
  void toClusterToolDefinition() {
    RouterTool tool = minimal("my_tool", "does stuff", (args, key) -> null);
    ClusterToolDefinition def = tool.toClusterToolDefinition();

    assertAll(
        () -> assertEquals("my_tool", def.name()),
        () -> assertEquals("does stuff", def.description()),
        () -> assertEquals(ToolMode.MCP, def.usage()),
        () -> assertFalse(def.needsNarration()),
        () -> assertEquals("internal", def.source()));
  }

  @Test
  @DisplayName("toClusterToolDefinition forwards parameters from parameters()")
  void toClusterToolDefinitionWithParameters() {
    RouterTool tool =
        new RouterTool() {
          @Override
          public String name() {
            return "parameterized";
          }

          @Override
          public String description() {
            return "has params";
          }

          @Override
          public Predicate<String> matcher() {
            return s -> true;
          }

          @Override
          public List<ToolParameter> parameters() {
            return List.of(new ToolParameter("input", "the input"));
          }

          @Override
          public ToolExecutor executor() {
            return (args, key) -> null;
          }
        };

    ClusterToolDefinition def = tool.toClusterToolDefinition();
    assertEquals(1, def.parameters().size());
    assertEquals("input", def.parameters().get(0).name());
  }
}
