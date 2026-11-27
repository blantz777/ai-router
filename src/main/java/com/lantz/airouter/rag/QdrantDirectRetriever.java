package com.lantz.airouter.rag;

import com.lantz.airouter.classifier.FollowUp;
import com.lantz.airouter.metrics.RouterMeters;
import com.lantz.airouter.metrics.Spans;
import com.lantz.rag.QdrantSearcher;
import com.lantz.rag.RagContract;
import com.lantz.rag.ScoredSegment;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.onnx.allminilml6v2.AllMiniLmL6V2EmbeddingModel;
import dev.langchain4j.rag.content.Content;
import dev.langchain4j.rag.content.retriever.ContentRetriever;
import dev.langchain4j.rag.query.Query;
import io.qdrant.client.QdrantClient;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Direct Qdrant retriever over the gRPC client (LangChain4j's QdrantEmbeddingStore search needed
 * vectors returned for its own re-scoring; this reads Qdrant's scores and payload only).
 *
 * <p>Payload contract (written by ingest-watcher) lives in rag-common: {@link RagContract} for the
 * keys, {@link QdrantSearcher} for the search and payload decoding.
 */
public class QdrantDirectRetriever implements ContentRetriever {

  private static final Logger log = LoggerFactory.getLogger(QdrantDirectRetriever.class);

  private final QdrantSearcher searcher;
  private final String collectionName;
  private final int maxResults;
  private final float minScore;
  private final TeiScoringModel scoringModel;
  private final double rerankerMinScore;
  private final int maxSurvivors;
  private final double gateMinScore;
  private final Function<Object, Set<String>> sourcesFor;

  public QdrantDirectRetriever(
      final QdrantClient qdrantClient,
      final AllMiniLmL6V2EmbeddingModel embeddingModel,
      final String collectionName,
      final int maxResults,
      final float minScore,
      final TeiScoringModel scoringModel,
      final double rerankerMinScore,
      final int maxSurvivors) {
    this(
        qdrantClient,
        embeddingModel,
        collectionName,
        maxResults,
        minScore,
        scoringModel,
        rerankerMinScore,
        maxSurvivors,
        0,
        memoryId -> Set.of());
  }

  /**
   * Creates the retriever with a probe gate and a source scope (Ai-router#23).
   *
   * @param gateMinScore below this best score nothing is retrieved; {@code 0}: no gate
   * @param sourcesFor the sources a query's chat memory id is limited to; empty: all
   */
  @SuppressWarnings("PMD.ExcessiveParameterList")
  public QdrantDirectRetriever(
      final QdrantClient qdrantClient,
      final AllMiniLmL6V2EmbeddingModel embeddingModel,
      final String collectionName,
      final int maxResults,
      final float minScore,
      final TeiScoringModel scoringModel,
      final double rerankerMinScore,
      final int maxSurvivors,
      final double gateMinScore,
      final Function<Object, Set<String>> sourcesFor) {
    this.gateMinScore = gateMinScore;
    this.sourcesFor = sourcesFor;
    this.searcher = new QdrantSearcher(qdrantClient, collectionName, embeddingModel);
    this.collectionName = collectionName;
    this.maxResults = maxResults;
    this.minScore = minScore;
    this.scoringModel = scoringModel;
    this.rerankerMinScore = rerankerMinScore;
    this.maxSurvivors = maxSurvivors;
  }

  /**
   * The text to search with: what the router passed as {@link FollowUp#SEARCH_TEXT} (a follow-up or
   * continuation joined to its previous question), else the query itself — joined to the previous
   * question when it is a pronoun follow-up, using the session messages in the query metadata.
   */
  static String searchText(final Query query) {
    final dev.langchain4j.rag.query.Metadata meta = query.metadata();
    if (meta == null) return query.text();
    final dev.langchain4j.invocation.InvocationParameters params = meta.invocationParameters();
    final Object routed = params == null ? null : params.get(FollowUp.SEARCH_TEXT);
    if (routed instanceof String text && !text.isBlank()) return text;
    return FollowUp.refersBack(query.text(), meta.chatMemory())
        ? FollowUp.withPreviousExchange(query.text(), meta.chatMemory())
        : query.text();
  }

  /** Whether the router marked this call as already searched ({@link FollowUp#NO_RETRIEVAL}). */
  static boolean alreadySearched(final Query query) {
    final dev.langchain4j.rag.query.Metadata meta = query.metadata();
    if (meta == null || meta.invocationParameters() == null) return false;
    return Boolean.TRUE.equals(meta.invocationParameters().get(FollowUp.NO_RETRIEVAL));
  }

  @Override
  public List<Content> retrieve(final Query query) {
    if (alreadySearched(query)) {
      log.info("Qdrant retrieval: skipped — the RAG route already searched and found nothing");
      return Collections.emptyList();
    }
    final long start = System.nanoTime();
    // Ai-router#1 phase G: the search, the gate and the rerank, as one span (rerank its own).
    try (Spans.OpenSpan span = Spans.open("rag.retrieval", "collection", collectionName)) {
      return retrieve(query, start, span);
    }
  }

  private List<Content> retrieve(final Query query, final long start, final Spans.OpenSpan span) {
    try {
      final String searchText = searchText(query);
      final Set<String> sources =
          query.metadata() == null ? Set.of() : sourcesFor.apply(query.metadata().chatMemoryId());
      log.info(
          "Qdrant retrieval: querying '{}' minScore={} maxResults={}{}",
          collectionName,
          minScore,
          maxResults,
          sources.isEmpty() ? "" : " sources=" + sources);
      final List<ScoredSegment> hits = searcher.search(searchText, maxResults, minScore, sources);
      span.tag("hits", hits.size());
      log.info(
          "Qdrant retrieval: got {} results — scores: {}",
          hits.size(),
          hits.stream().map(h -> String.format("%.4f", h.score())).toList());
      // Ai-router#23: a prompt that isn't about the knowledge base gets nothing, and the
      // reranker isn't asked. Sources the client named are asked for on purpose: no gate.
      if (gateMinScore > 0
          && sources.isEmpty()
          && (hits.isEmpty() || hits.get(0).score() < gateMinScore)) {
        log.info(
            "Qdrant retrieval: best score {} below the gate {} — nothing retrieved",
            hits.isEmpty() ? "none" : String.format("%.4f", hits.get(0).score()),
            gateMinScore);
        com.lantz.airouter.feedback.RequestTrace.retrieved(0);
        return Collections.emptyList();
      }
      final List<Content> contents = hits.stream().map(h -> Content.from(h.segment())).toList();
      final List<Content> kept = applyReranking(contents, searchText);
      com.lantz.airouter.feedback.RequestTrace.retrieved(kept.size());
      span.tag("kept", kept.size());
      // Ai-router#1: a retrieval past the gate (one the gate stops isn't about the documents).
      RouterMeters.retrieval(collectionName, kept.size(), System.nanoTime() - start);
      return kept;
    } catch (Exception e) {
      span.error(e);
      log.warn(
          "Qdrant retrieval failed for collection '{}' — proceeding without context",
          collectionName,
          e);
      return Collections.emptyList();
    }
  }

  List<Content> applyReranking(final List<Content> contents, final String queryText) {
    if (scoringModel == null || contents.isEmpty()) {
      return contents;
    }
    // ingest-watcher#5: the reranker also reads the document's one-line summary, where it has one
    // (measured on the golden set's documentation questions: R@1 0.67 -> 0.74, MRR 0.79 -> 0.83).
    List<TextSegment> segments =
        contents.stream()
            .map(Content::textSegment)
            .map(QdrantDirectRetriever::withSummary)
            .toList();
    List<Double> scores;
    final long start = System.nanoTime();
    try (Spans.OpenSpan span =
        Spans.open("rag.rerank", "collection", collectionName).tag("candidates", segments.size())) {
      try {
        scores = scoringModel.scoreAll(segments, queryText);
      } catch (TeiScoringModel.Unavailable e) {
        span.error(e);
        throw e;
      }
      RouterMeters.rerank(collectionName, System.nanoTime() - start);
    } catch (TeiScoringModel.Unavailable e) {
      RouterMeters.rerank(collectionName, System.nanoTime() - start);
      // Ai-router#12: Qdrant's best few, not "nothing matched".
      final int keep = maxSurvivors > 0 ? maxSurvivors : contents.size();
      log.info("Reranker: unavailable, keeping Qdrant's top {} of {}", keep, contents.size());
      return contents.subList(0, Math.min(keep, contents.size()));
    }
    record Scored(Content content, double score) {}
    List<Scored> filtered = new ArrayList<>();
    for (int i = 0; i < contents.size(); i++) {
      if (scores.get(i) >= rerankerMinScore) {
        filtered.add(new Scored(contents.get(i), scores.get(i)));
      }
    }
    filtered.sort((a, b) -> Double.compare(b.score(), a.score()));
    if (maxSurvivors > 0 && filtered.size() > maxSurvivors) {
      filtered = filtered.subList(0, maxSurvivors);
    }
    log.info(
        "Reranker: {}/{} chunks survived minScore={} (cap={})",
        filtered.size(),
        contents.size(),
        rerankerMinScore,
        maxSurvivors > 0 ? maxSurvivors : "none");
    return filtered.stream().map(Scored::content).toList();
  }

  /**
   * The text the reranker scores: the document's summary (rag-common's {@code summary} payload key,
   * one sentence from Apple's on-device model) on its own line before the chunk, when the document
   * has one; the chunk alone otherwise.
   *
   * @param segment a retrieved chunk
   * @return the segment to score
   */
  public static TextSegment withSummary(final TextSegment segment) {
    final String summary = segment.metadata().getString(com.lantz.rag.RagContract.SUMMARY);
    return summary == null || summary.isBlank()
        ? segment
        : TextSegment.from(summary.strip() + "\n" + segment.text(), segment.metadata());
  }
}
