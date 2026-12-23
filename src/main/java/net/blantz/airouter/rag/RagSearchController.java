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

import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.onnx.allminilml6v2.AllMiniLmL6V2EmbeddingModel;
import io.qdrant.client.QdrantClient;
import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import net.blantz.airouter.config.QdrantConfig;
import net.blantz.airouter.config.RerankerConfig;
import net.blantz.airouter.config.ThisHost;
import net.blantz.rag.QdrantSearcher;
import net.blantz.rag.RagContract;
import net.blantz.rag.ScoredSegment;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code GET /api/rag/search} (Ai-router#13): what retrieval finds for a question in {@code
 * documents_v2}, before and after the reranker, for the retrieval eval ({@code evals/retrieval.py})
 * to measure recall@k against. The same embedding model, collection and reranker as the agents'
 * retrievers, without their thresholds (every hit, so recall at 20 can be read). From the router's
 * host only ({@link ThisHost}).
 */
@RestController
public class RagSearchController {

  /** Hits at most per request. */
  static final int MAX_LIMIT = 50;

  /** One hit: the document's path and source, and the score that ranked it. */
  record Hit(String path, String source, double score) {}

  private final QdrantSearcher searcher;
  private final @Nullable TeiScoringModel reranker;

  /**
   * Creates the controller.
   *
   * @param client the shared Qdrant client
   * @param embeddingModel the model {@code documents_v2} was embedded with
   * @param qdrant the collection
   * @param rerankerConfig the reranker ({@code null} model when it's off)
   */
  @org.springframework.beans.factory.annotation.Autowired
  public RagSearchController(
      final QdrantClient client,
      final AllMiniLmL6V2EmbeddingModel embeddingModel,
      final QdrantConfig qdrant,
      final RerankerConfig rerankerConfig) {
    this(
        new QdrantSearcher(client, qdrant.getCollection(), embeddingModel),
        rerankerConfig.isEnabled()
                && rerankerConfig.getBaseUrl() != null
                && !rerankerConfig.getBaseUrl().isBlank()
            ? new TeiScoringModel(rerankerConfig.getBaseUrl(), rerankerConfig.getTimeout())
            : null);
  }

  RagSearchController(final QdrantSearcher searcher, final @Nullable TeiScoringModel reranker) {
    this.searcher = searcher;
    this.reranker = reranker;
  }

  /**
   * Searches the documents.
   *
   * @param q the question
   * @param limit hits per list (at most {@value #MAX_LIMIT})
   * @param request the HTTP request (its caller's address)
   * @return {@code {"vector": [hit], "reranked": [hit] | null}}, or 403 off this host
   * @throws ExecutionException if Qdrant fails
   * @throws InterruptedException if interrupted
   */
  @GetMapping("/api/rag/search")
  public ResponseEntity<Map<String, Object>> search(
      @RequestParam final String q,
      @RequestParam(defaultValue = "20") final int limit,
      final HttpServletRequest request)
      throws ExecutionException, InterruptedException {
    if (!ThisHost.is(request.getRemoteAddr())) {
      return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
    }
    final List<ScoredSegment> found = searcher.search(q, Math.clamp(limit, 1, MAX_LIMIT), 0f);
    final List<Hit> vector = new ArrayList<>();
    for (final ScoredSegment s : found) vector.add(hit(s.segment(), s.score()));
    final Map<String, Object> out = new LinkedHashMap<>();
    out.put("vector", vector);
    out.put("reranked", rerank(q, found).orElse(null));
    return ResponseEntity.ok(out);
  }

  /** The hits in the reranker's order; empty when it's off or unavailable. */
  private java.util.Optional<List<Hit>> rerank(final String q, final List<ScoredSegment> found) {
    if (reranker == null || found.isEmpty()) return java.util.Optional.empty();
    final List<Double> scores;
    try {
      scores = reranker.scoreAll(found.stream().map(ScoredSegment::segment).toList(), q);
    } catch (TeiScoringModel.Unavailable e) {
      return java.util.Optional.empty();
    }
    final List<Hit> hits = new ArrayList<>();
    for (int i = 0; i < found.size(); i++) hits.add(hit(found.get(i).segment(), scores.get(i)));
    hits.sort(Comparator.comparingDouble(Hit::score).reversed());
    return java.util.Optional.of(hits);
  }

  private static Hit hit(final TextSegment segment, final double score) {
    final String path = segment.metadata().getString(RagContract.PATH);
    final String source = segment.metadata().getString(RagContract.SOURCE);
    return new Hit(path == null ? "" : path, source == null ? "" : source, score);
  }
}
