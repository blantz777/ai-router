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

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.function.Predicate;
import net.blantz.airouter.utils.ToolMode;
import net.blantz.mcp.api.ToolExecutor;
import net.blantz.mcp.api.ToolParameter;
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
