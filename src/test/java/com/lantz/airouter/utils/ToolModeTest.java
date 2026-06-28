package com.lantz.airouter.utils;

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
