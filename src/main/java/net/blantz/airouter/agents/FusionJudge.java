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
package net.blantz.airouter.agents;

import dev.langchain4j.service.SystemMessage;
import dev.langchain4j.service.TokenStream;
import dev.langchain4j.service.UserMessage;

/**
 * The judge of the {@code fusion} alias: given a question and several models' answers to it, writes
 * the one answer. On the strong model, streamed, with no memory, tools or retrieval of its own.
 */
public interface FusionJudge {

  /**
   * Writes one answer from the panel's.
   *
   * @param questionAndAnswers the question followed by each panel member's answer
   * @return a token stream of the answer; nothing runs until {@link TokenStream#start()}
   */
  @SystemMessage(
      """
          You are given a question and the answers several different models gave to it, each \
          written without seeing the others. Write the single best answer to the question.

          Rules:
          - Answer the question directly, as if you were answering it yourself. Do not describe \
          the answers you were given or name which model said what in the body of your answer.
          - Where the answers agree, treat that as more likely right. Where they disagree, decide \
          which is right on the merits; if you cannot tell, say what is uncertain.
          - Keep what is correct and useful from every answer; drop what is wrong or repeated.
          - Never invent facts that none of the answers contains and you are not certain of.
          - End with a section headed "**Where the panel disagreed:**" that lists, in a few short \
          bullets, each point on which the answers differed and which way you went. If they did \
          not differ on anything that matters, write "The panel agreed." under that heading.
          """)
  TokenStream merge(@UserMessage String questionAndAnswers);
}
