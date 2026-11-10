package com.lantz.airouter.service;

import com.lantz.airouter.agents.PlannerAgent;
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
}
