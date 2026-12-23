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

import java.util.List;

/**
 * Thrown by {@link net.blantz.airouter.service.ToolCallSupport#buildToolArguments} when a tool has
 * required parameters beyond the one filled from the raw prompt (the {@code default} case, used for
 * tools with no dedicated extractor — typically external MCP tools) that cannot be reliably
 * extracted.
 *
 * <p>Only the tool's first declared parameter is ever filled from free text in that fallback path;
 * any other required parameter is a strong sign the match was a false positive, or that the caller
 * needs to supply more specific information before the tool can actually be invoked. Callers should
 * catch this and surface {@link #missingParameters()} to the user rather than dispatching a call
 * that the remote tool will reject anyway.
 */
public class MissingToolArgumentsException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  /** The MCP tool name that could not be fully populated. */
  private final String toolName;

  /** Required parameter names, beyond the first, with no extracted value. */
  private final List<String> missingParameters;

  /**
   * Creates an exception describing which tool and parameters could not be extracted.
   *
   * @param toolName the MCP tool name that could not be fully populated
   * @param missingParameters required parameter names, beyond the first, with no extracted value
   */
  public MissingToolArgumentsException(
      final String toolName, final List<String> missingParameters) {
    super(
        "Tool '"
            + toolName
            + "' requires additional parameters that could not be extracted from the prompt: "
            + String.join(", ", missingParameters));
    this.toolName = toolName;
    this.missingParameters = List.copyOf(missingParameters);
  }

  /**
   * Returns the MCP tool name that triggered this exception.
   *
   * @return the tool name; never {@code null}
   */
  public String toolName() {
    return toolName;
  }

  /**
   * Returns the required parameter names that could not be filled.
   *
   * @return an unmodifiable, non-empty list of parameter names
   */
  public List<String> missingParameters() {
    return missingParameters;
  }
}
