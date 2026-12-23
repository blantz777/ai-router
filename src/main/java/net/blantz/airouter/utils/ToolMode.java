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
