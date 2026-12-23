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
import net.blantz.airouter.agents.CoderAgent;
import net.blantz.airouter.utils.ToolUtils;
import org.springframework.stereotype.Component;

/** {@code code} → {@link CoderAgent}, its token stream collected into one answer. */
@Component
public class CodeRouteHandler implements RouteHandler {

  private final CoderAgent coderAgent;

  /**
   * Creates the handler.
   *
   * @param coderAgent the coder agent
   */
  public CodeRouteHandler(final CoderAgent coderAgent) {
    this.coderAgent = coderAgent;
  }

  @Override
  public Role role() {
    return Role.CODE;
  }

  @Override
  public String label() {
    return "CoderAgent";
  }

  @Override
  public String answer(final RouteDecision decision, final String sid, final String prompt) {
    return ToolUtils.collectStream(coderAgent.code(sid, prompt));
  }

  @Override
  public boolean streams() {
    return true;
  }

  /** Streams the coder's answer as it is written. */
  @Override
  public void stream(
      final RouteDecision decision,
      final String sid,
      final String prompt,
      final Consumer<String> onText) {
    StreamAwait.forward(coderAgent.code(sid, prompt), onText, "coder");
  }
}
