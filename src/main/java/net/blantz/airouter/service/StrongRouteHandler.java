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
import org.springframework.stereotype.Component;

/**
 * {@code brainiac} → {@link StrongAnswerService} (the configured provider); streams when that is
 * the local StrongAgent.
 */
@Component
public class StrongRouteHandler implements RouteHandler {

  private final StrongAnswerService strong;

  /**
   * Creates the handler.
   *
   * @param strong strong answers
   */
  public StrongRouteHandler(final StrongAnswerService strong) {
    this.strong = strong;
  }

  @Override
  public Role role() {
    return Role.STRONG;
  }

  @Override
  public String label() {
    return "StrongAgent (via " + strong.provider() + ")";
  }

  @Override
  public String answer(final RouteDecision decision, final String sid, final String prompt) {
    return strong.generate(decision, sid, prompt);
  }

  @Override
  public boolean streams() {
    return strong.streams();
  }

  @Override
  public void stream(
      final RouteDecision decision,
      final String sid,
      final String prompt,
      final Consumer<String> onText) {
    strong.stream(decision, sid, prompt, onText);
  }
}
