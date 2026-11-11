package com.lantz.airouter.service;

import java.util.regex.Pattern;

/**
 * The part of a prompt that tool matching reads: the prompt without its fenced code blocks.
 * Attached files arrive as fenced blocks (Spock labels them with their path), and their words —
 * "Creates", "application", "review" — would otherwise trigger keyword tools such as {@code
 * create_app} that the user never asked for. Matching the typed words only keeps "review the file
 * Foo.java" working while a question about an attached class stays a question.
 */
public final class ToolMatchText {

  /** A fenced block: a line of 3+ backticks or tildes, through the same fence on its own line. */
  private static final Pattern FENCED =
      Pattern.compile("(?ms)^[ \\t]*(`{3,}|~{3,})[^\\n]*\\n.*?^[ \\t]*\\1[ \\t]*$\\n?");

  /** An opening fence that is never closed: everything after it is code. */
  private static final Pattern UNCLOSED = Pattern.compile("(?ms)^[ \\t]*(`{3,}|~{3,}).*\\z");

  private ToolMatchText() {}

  /**
   * Returns the prompt without fenced code blocks, trimmed.
   *
   * @param prompt the user prompt (may be {@code null})
   * @return the text to match tools against; empty when the prompt is only code
   */
  public static String of(final String prompt) {
    if (prompt == null || prompt.isEmpty()) return "";
    final String withoutBlocks = FENCED.matcher(prompt).replaceAll("");
    return UNCLOSED.matcher(withoutBlocks).replaceAll("").strip();
  }
}
