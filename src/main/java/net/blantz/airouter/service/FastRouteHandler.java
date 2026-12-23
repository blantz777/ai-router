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

import net.blantz.airouter.agents.FastAgent;
import org.springframework.stereotype.Component;

/** {@code fast} (and any category no other handler answers) → {@link FastAgent}. */
@Component
public class FastRouteHandler implements RouteHandler {

  private final FastAgent fastAgent;

  /**
   * Creates the handler.
   *
   * @param fastAgent the fast agent
   */
  public FastRouteHandler(final FastAgent fastAgent) {
    this.fastAgent = fastAgent;
  }

  @Override
  public Role role() {
    return Role.FAST;
  }

  @Override
  public String label() {
    return "FastAgent";
  }

  @Override
  public String answer(final RouteDecision decision, final String sid, final String prompt) {
    return fastAgent.chat(sid, prompt);
  }
}
