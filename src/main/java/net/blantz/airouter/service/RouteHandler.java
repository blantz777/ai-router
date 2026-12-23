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

import java.util.function.Consumer;

/**
 * Answers one routing category ({@link Role}). {@link CategoryRouter} holds one handler per role
 * and runs the keyword-tool step and the timing log around it.
 */
public interface RouteHandler {

  /**
   * The role this handler answers.
   *
   * @return the role
   */
  Role role();

  /**
   * Names what answers this category, for the dispatch log.
   *
   * @return the label (e.g. {@code PlannerAgent})
   */
  String label();

  /**
   * Answers the prompt.
   *
   * @param decision the request's route decision
   * @param sid the session id
   * @param prompt the user prompt
   * @return the answer
   */
  String answer(RouteDecision decision, String sid, String prompt);

  /**
   * Whether {@link #stream} hands the answer over progressively. When {@code false}, a streaming
   * request is answered by {@link CategoryRouter#route} as one piece.
   *
   * @return {@code true} for a streaming handler
   */
  default boolean streams() {
    return false;
  }

  /**
   * Streams the answer, handing each piece to {@code onText}; by default the whole {@link #answer}
   * as one piece.
   *
   * @param decision the request's route decision
   * @param sid the session id
   * @param prompt the user prompt
   * @param onText receives each piece of the answer, in order
   */
  default void stream(
      final RouteDecision decision,
      final String sid,
      final String prompt,
      final Consumer<String> onText) {
    onText.accept(answer(decision, sid, prompt));
  }
}
