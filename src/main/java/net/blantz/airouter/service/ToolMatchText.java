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
package net.blantz.airouter.service;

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
