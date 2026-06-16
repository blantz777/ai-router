package com.lantz.airouter.utils;

/** Controls which dispatch paths a tool participates in. */
public enum ToolMode {
  MCP("mcp"),
  LLM("llm"),
  BOTH("both"),
  NONE("none");

  private final String key;

  ToolMode(final String key) {
    this.key = key;
  }

  public String key() {
    return key;
  }
}
