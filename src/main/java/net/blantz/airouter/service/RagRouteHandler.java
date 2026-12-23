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

import dev.langchain4j.rag.content.Content;
import dev.langchain4j.service.Result;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import net.blantz.airouter.agents.RagAgent;
import net.blantz.airouter.rag.RagSources;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * {@code rag} → {@link RagAgent}, searching the knowledge base with the decision's search text.
 * Streams from {@link RagAgent#answerStream}, handing each piece over as the fast model writes it.
 * Both forms end with the documents the answer drew on ({@link RagSources}, Ai-router#23). When no
 * chunk survives retrieval and reranking, neither answers: they throw {@link NoDocuments} and the
 * question goes on to StrongAgent ({@link CategoryRouter}), instead of the RAG model replying "No
 * document in the knowledge base matched" to "What is Java JPA"; StrongAgent doesn't search the
 * knowledge base again ({@link RouteDecision#afterEmptySearch}). A request for the knowledge base
 * by name (the {@code rag} alias) keeps its RAG answer.
 */
@Component
public class RagRouteHandler implements RouteHandler {

  private static final Logger log = LoggerFactory.getLogger(RagRouteHandler.class);

  private final RagAgent ragAgent;

  /** Nothing in the knowledge base answers the question: the caller routes it elsewhere. */
  public static final class NoDocuments extends RuntimeException {
    private static final long serialVersionUID = 1L;

    /** Creates the signal. */
    public NoDocuments() {
      this(null);
    }

    /**
     * Creates the signal for a stream that stopped at it.
     *
     * @param cause the stream's failure (may be {@code null})
     */
    public NoDocuments(final @Nullable Throwable cause) {
      super("No document in the knowledge base matched", cause, false, false);
    }
  }

  /**
   * Whether retrieval found nothing: the RAG retriever's "no matching documents" note is all it
   * gave ({@link RagSources#NO_MATCHING_DOCUMENTS}; it never gives an empty list).
   */
  static boolean nothingFound(final @Nullable List<Content> contents) {
    if (contents == null || contents.isEmpty()) return false;
    return contents.stream()
        .allMatch(
            c ->
                c.textSegment() == null
                    || RagSources.NO_MATCHING_DOCUMENTS.equals(c.textSegment().text()));
  }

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
    if (!decision.explicitRag() && nothingFound(result.sources())) throw new NoDocuments();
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
    // Asked for the knowledge base by name: its answer stands, "no document matched" included.
    if (decision.explicitRag()) {
      StreamAwait.forward(
          ragAgent.answerStream(sid, prompt, decision.searchParams()).onRetrieved(retrieved::set),
          onText,
          "RAG");
      final String sources = RagSources.line(retrieved.get());
      if (!sources.isEmpty()) onText.accept(sources);
      return;
    }
    // Retrieval runs before the first piece: with nothing found, the first piece stops the stream
    // (the client sees none of it) and the question goes on.
    try {
      StreamAwait.forward(
          ragAgent.answerStream(sid, prompt, decision.searchParams()).onRetrieved(retrieved::set),
          text -> {
            if (nothingFound(retrieved.get())) throw new NoDocuments();
            onText.accept(text);
          },
          "RAG");
    } catch (IllegalStateException e) {
      if (nothingFound(retrieved.get())) throw new NoDocuments(e);
      throw e;
    }
    if (nothingFound(retrieved.get())) throw new NoDocuments();
    final String sources = RagSources.line(retrieved.get());
    if (!sources.isEmpty()) onText.accept(sources);
  }
}
