package com.lantz.airouter.service;

import com.lantz.airouter.agents.CoderAgent;
import com.lantz.airouter.utils.ToolUtils;
import java.util.function.Consumer;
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
