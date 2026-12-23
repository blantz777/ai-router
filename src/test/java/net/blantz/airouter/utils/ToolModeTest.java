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
package net.blantz.airouter.utils;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("ToolMode")
class ToolModeTest {

  @Test
  @DisplayName("MCP key is mcp")
  void mcpKey() {
    assertEquals("mcp", ToolMode.MCP.key());
  }

  @Test
  @DisplayName("LLM key is llm")
  void llmKey() {
    assertEquals("llm", ToolMode.LLM.key());
  }

  @Test
  @DisplayName("BOTH key is both")
  void bothKey() {
    assertEquals("both", ToolMode.BOTH.key());
  }

  @Test
  @DisplayName("NONE key is none")
  void noneKey() {
    assertEquals("none", ToolMode.NONE.key());
  }

  @Test
  @DisplayName("all four values are present")
  void allValues() {
    assertEquals(4, ToolMode.values().length);
  }
}
