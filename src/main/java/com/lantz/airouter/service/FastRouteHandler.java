package com.lantz.airouter.service;

import com.lantz.airouter.agents.FastAgent;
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
