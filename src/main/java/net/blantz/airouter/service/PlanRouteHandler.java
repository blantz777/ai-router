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
import net.blantz.airouter.agents.PlannerAgent;
import org.springframework.stereotype.Component;

/** {@code plan} → {@link PlannerAgent}. */
@Component
public class PlanRouteHandler implements RouteHandler {

  private final PlannerAgent plannerAgent;

  /**
   * Creates the handler.
   *
   * @param plannerAgent the planner agent
   */
  public PlanRouteHandler(final PlannerAgent plannerAgent) {
    this.plannerAgent = plannerAgent;
  }

  @Override
  public Role role() {
    return Role.PLAN;
  }

  @Override
  public String label() {
    return "PlannerAgent";
  }

  @Override
  public String answer(final RouteDecision decision, final String sid, final String prompt) {
    return plannerAgent.plan(sid, prompt);
  }

  @Override
  public boolean streams() {
    return true;
  }

  /** Streams the plan as it is written. */
  @Override
  public void stream(
      final RouteDecision decision,
      final String sid,
      final String prompt,
      final Consumer<String> onText) {
    StreamAwait.forward(plannerAgent.planStream(sid, prompt), onText, "planner");
  }
}
