package com.lantz.airouter.service;

import com.lantz.airouter.agents.RagAgent;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * {@code rag} → {@link RagAgent}, searching the knowledge base with the decision's search text.
 * Streams from {@link RagAgent#answerStream}, handing each piece over as the fast model writes it.
 */
@Component
public class RagRouteHandler implements RouteHandler {

  private static final Logger log = LoggerFactory.getLogger(RagRouteHandler.class);

  private final RagAgent ragAgent;

  /**
   * Creates the handler.
   *
   * @param ragAgent the RAG agent
   */
  public RagRouteHandler(final RagAgent ragAgent) {
    this.ragAgent = ragAgent;
  }

  @Override
  public Role role() {
    return Role.RAG;
  }

  @Override
  public String label() {
    return "RagAgent";
  }

  @Override
  public String answer(final RouteDecision decision, final String sid, final String prompt) {
    return ragAgent.answer(sid, prompt, decision.searchParams());
  }

  @Override
  public boolean streams() {
    return true;
  }

  @Override
  public void stream(
      final RouteDecision decision,
      final String sid,
      final String prompt,
      final Consumer<String> onText) {
    log.info("Dispatch: category='rag' → RagAgent (streaming) session={}", sid);
    final CompletableFuture<Void> done = new CompletableFuture<>();
    ragAgent
        .answerStream(sid, prompt, decision.searchParams())
        .onPartialResponse(onText)
        .onCompleteResponse(r -> done.complete(null))
        .onError(done::completeExceptionally)
        .start();
    StreamAwait.await(done, "RAG");
  }
}
