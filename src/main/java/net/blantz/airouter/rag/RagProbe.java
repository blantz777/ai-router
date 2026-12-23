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
package net.blantz.airouter.rag;

import dev.langchain4j.model.embedding.onnx.allminilml6v2.AllMiniLmL6V2EmbeddingModel;
import io.qdrant.client.QdrantClient;
import java.time.Instant;
import net.blantz.airouter.config.QdrantConfig;
import net.blantz.rag.QdrantSearcher;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Decides whether a factual question under {@code auto} should go to the RAG route.
 *
 * <p>{@link net.blantz.airouter.classifier.PromptClassifier} cannot tell from wording alone whether
 * "what does IDIC stand for?" is about the knowledge base or general knowledge, so it returns
 * {@code probe}. This component then runs one top-1 Qdrant search (no payload, no reranker — about
 * a second) and reports a match when the best chunk scores at least {@code
 * cluster.routing.rag-probe-min-score}.
 *
 * <p>Measured 2026-10-29 on {@code documents_v2}: wiki questions scored 0.63–0.76 (IDIC 0.65,
 * Treaty of Algeron 0.63), general ones 0.43–0.58 (capital of France 0.58, boiling an egg 0.51). A
 * false match only costs the RAG route's extra latency (it uses the same fast model); a miss falls
 * back to FastAgent, the behaviour before this probe existed.
 */
@Component
public class RagProbe {

  private static final Logger log = LoggerFactory.getLogger(RagProbe.class);

  private final QdrantSearcher searcher;
  private final double minScore;
  private final double recentMinScore;

  /**
   * Creates the probe.
   *
   * @param qdrantClient the shared Qdrant client
   * @param embeddingModel the embedding model the collection was built with
   * @param qdrantConfig supplies the collection name
   * @param minScore best-chunk similarity needed to route to RAG ({@code
   *     cluster.routing.rag-probe-min-score}); {@code 0} or less disables the probe
   * @param recentMinScore best similarity among recently published chunks needed to answer a news
   *     question from the knowledge base instead of a web search ({@code
   *     cluster.routing.recent-probe-min-score}); {@code 0} or less disables that probe
   */
  public RagProbe(
      final QdrantClient qdrantClient,
      final AllMiniLmL6V2EmbeddingModel embeddingModel,
      final QdrantConfig qdrantConfig,
      @Value("${cluster.routing.rag-probe-min-score:0.60}") final double minScore,
      @Value("${cluster.routing.recent-probe-min-score:0.60}") final double recentMinScore) {
    this.searcher = new QdrantSearcher(qdrantClient, qdrantConfig.getCollection(), embeddingModel);
    this.minScore = minScore;
    this.recentMinScore = recentMinScore;
  }

  /**
   * Returns whether the knowledge base holds a chunk close enough to the prompt to answer from. Any
   * failure (Qdrant down, timeout) counts as no match, so the question still gets answered.
   *
   * @param prompt the user prompt
   * @return {@code true} to route to RAG, {@code false} to route to FastAgent
   */
  public boolean hasRelevantDocuments(final String prompt) {
    return matches(prompt, null, minScore);
  }

  /**
   * Returns whether the knowledge base holds a chunk published since {@code since} close enough to
   * the prompt to answer a news question from (Ai-router#31): "this week's Java news" is answered
   * from the week's InfoQ and Baeldung items instead of a web search's top five. Any failure counts
   * as no match, so the question still gets its web search.
   *
   * @param prompt the user prompt
   * @param since the earliest publish time the question's words allow
   * @return {@code true} to answer from the recent items
   */
  public boolean hasRecentDocuments(final String prompt, final Instant since) {
    return matches(prompt, since, recentMinScore);
  }

  private boolean matches(final String prompt, final @Nullable Instant since, final double bar) {
    if (bar <= 0 || prompt == null || prompt.isBlank()) return false;
    final String what = since == null ? "" : " since " + since;
    final long t = System.currentTimeMillis();
    try {
      final double top = searcher.topScore(prompt, since);
      final boolean match = top >= bar;
      log.info(
          "RagProbe: top score{} {} {} {} → {} in {}ms",
          what,
          String.format("%.4f", top),
          match ? ">=" : "<",
          bar,
          match ? "match" : "no match",
          System.currentTimeMillis() - t);
      return match;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      log.warn("RagProbe: interrupted — no match");
      return false;
    } catch (Exception e) {
      log.warn("RagProbe: search failed — no match: {}", e.getMessage());
      return false;
    }
  }
}
