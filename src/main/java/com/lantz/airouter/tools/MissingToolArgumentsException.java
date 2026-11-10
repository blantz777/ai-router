package com.lantz.airouter.tools;

import java.util.List;

/**
 * Thrown by {@link com.lantz.airouter.service.ToolCallSupport#buildToolArguments} when a tool has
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
