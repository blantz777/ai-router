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
package net.blantz.airouter.classifier;

import java.util.regex.Pattern;

/**
 * Removes a request to speak the answer ("… And speak the response", "read it to me", "say it out
 * loud") from the text a prompt is routed and searched by. Spock speaks an answer when the prompt
 * asks (spock#14), but the words say nothing about the subject and skew both: the reranker scored
 * the best chunk for "What is Java JPA" 0.685 and for "What is Java JPA? Speak the response" 0.042.
 * The model answering still sees the whole prompt.
 */
public final class SpokenAsk {

  // One clause asking for a spoken answer, with what joins it to the rest ("? And", ", please"). It
  // must end where the clause does and name the answer (it, the response), so a question about
  // speaking keeps its words: "How do screen readers read text aloud?", "speak the result of a
  // roll".
  private static final Pattern ASK =
      Pattern.compile(
          "(?:^|\\s*[.?!,;:]\\s*|\\s+)(?:(?:and|please|then|also)\\s+)*"
              + "(?:(?:read|say|speak|answer|reply|respond)"
              + "(?: (?:it|this|that|them|(?:the|your) (?:answer|reply|response|result)))?"
              + "(?: back)? (?:aloud|out loud)"
              + "|read (?:it |this |that |them |(?:the|your) (?:answer|reply|response|result) )?"
              + "(?:back |out )?to me"
              + "|read me (?:the|your) (?:answer|reply|response|result)"
              + "|speak (?:it|(?:the|your) (?:answer|reply|response|result)))"
              + "(?:\\s+please)?(?=\\s*(?:[.!?:,;]|$))[.!?:,;]*",
          Pattern.CASE_INSENSITIVE);

  private SpokenAsk() {}

  /**
   * Returns the prompt without its requests for a spoken answer.
   *
   * @param prompt the prompt (may be {@code null})
   * @return the rest of the prompt, trimmed; the prompt unchanged when nothing else is left
   */
  public static String strip(final String prompt) {
    if (prompt == null || prompt.isBlank()) return prompt;
    final String rest = ASK.matcher(prompt).replaceAll(" ").replaceAll("\\s{2,}", " ").strip();
    return rest.isEmpty() ? prompt : rest;
  }
}
