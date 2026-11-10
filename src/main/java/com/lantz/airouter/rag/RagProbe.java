package com.lantz.airouter.rag;

import com.lantz.airouter.config.QdrantConfig;
import com.lantz.rag.QdrantSearcher;
import dev.langchain4j.model.embedding.onnx.allminilml6v2.AllMiniLmL6V2EmbeddingModel;
import io.qdrant.client.QdrantClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Decides whether a factual question under {@code auto} should go to the RAG route.
 *
 * <p>{@link com.lantz.airouter.classifier.PromptClassifier} cannot tell from wording alone whether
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

  /**
   * Creates the probe.
   *
   * @param qdrantClient the shared Qdrant client
   * @param embeddingModel the embedding model the collection was built with
   * @param qdrantConfig supplies the collection name
   * @param minScore best-chunk similarity needed to route to RAG ({@code
   *     cluster.routing.rag-probe-min-score}); {@code 0} or less disables the probe
   */
  public RagProbe(
      final QdrantClient qdrantClient,
      final AllMiniLmL6V2EmbeddingModel embeddingModel,
      final QdrantConfig qdrantConfig,
      @Value("${cluster.routing.rag-probe-min-score:0.60}") final double minScore) {
    this.searcher = new QdrantSearcher(qdrantClient, qdrantConfig.getCollection(), embeddingModel);
    this.minScore = minScore;
  }

  /**
   * Returns whether the knowledge base holds a chunk close enough to the prompt to answer from. Any
   * failure (Qdrant down, timeout) counts as no match, so the question still gets answered.
   *
   * @param prompt the user prompt
   * @return {@code true} to route to RAG, {@code false} to route to FastAgent
   */
  public boolean hasRelevantDocuments(final String prompt) {
    if (minScore <= 0 || prompt == null || prompt.isBlank()) return false;
    final long t = System.currentTimeMillis();
    try {
      final double top = searcher.topScore(prompt);
      final boolean match = top >= minScore;
      log.info(
          "RagProbe: top score {} {} {} → {} in {}ms",
          String.format("%.4f", top),
          match ? ">=" : "<",
          minScore,
          match ? "match" : "no match",
          System.currentTimeMillis() - t);
      return match;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      log.warn("RagProbe: interrupted — routing to fast");
      return false;
    } catch (Exception e) {
      log.warn("RagProbe: search failed — routing to fast: {}", e.getMessage());
      return false;
    }
  }
}
