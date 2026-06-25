package com.lantz.airouter.utils;

/** Controls which dispatch paths a tool participates in. */
public enum ToolMode {
  /** Tool is available only via the MCP JSON-RPC path. */
  MCP("mcp"),
  /** Tool is available only via the LLM keyword-matching path. */
  LLM("llm"),
  /** Tool is available via both the MCP and LLM paths. */
  BOTH("both"),
  /** Tool is disabled and will be excluded from all dispatch paths. */
  NONE("none");

  private final String key;

  ToolMode(final String key) {
    this.key = key;
  }

  /**
   * Returns the lowercase string key for this mode.
   *
   * @return the mode key (e.g. {@code "mcp"}, {@code "none"})
   */
  public String key() {
    return key;
  }
}
