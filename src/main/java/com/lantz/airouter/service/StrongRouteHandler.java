package com.lantz.airouter.service;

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
