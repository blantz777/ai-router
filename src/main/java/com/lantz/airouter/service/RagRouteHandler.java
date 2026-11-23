package com.lantz.airouter.service;

import com.lantz.airouter.agents.RagAgent;
import com.lantz.airouter.rag.RagSources;
import dev.langchain4j.rag.content.Content;
import dev.langchain4j.service.Result;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * {@code rag} → {@link RagAgent}, searching the knowledge base with the decision's search text.
 * Streams from {@link RagAgent#answerStream}, handing each piece over as the fast model writes it.
 * Both forms end with the documents the answer drew on ({@link RagSources}, Ai-router#23).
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
    final Result<String> result = ragAgent.answer(sid, prompt, decision.searchParams());
    return result.content() + RagSources.line(result.sources());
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
    final AtomicReference<List<Content>> retrieved = new AtomicReference<>();
    StreamAwait.forward(
        ragAgent.answerStream(sid, prompt, decision.searchParams()).onRetrieved(retrieved::set),
        onText,
        "RAG");
    final String sources = RagSources.line(retrieved.get());
    if (!sources.isEmpty()) onText.accept(sources);
  }
}
