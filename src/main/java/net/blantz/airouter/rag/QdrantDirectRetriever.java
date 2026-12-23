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
import dev.langchain4j.rag.content.Content;
import dev.langchain4j.rag.content.retriever.ContentRetriever;
import dev.langchain4j.rag.query.Query;
import io.qdrant.client.QdrantClient;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import net.blantz.airouter.classifier.FollowUp;
import net.blantz.airouter.metrics.RouterMeters;
import net.blantz.airouter.metrics.Spans;
import net.blantz.rag.QdrantSearcher;
import net.blantz.rag.RagContract;
import net.blantz.rag.ScoredSegment;
import org.jspecify.annotations.Nullable;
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
  private final @Nullable TeiScoringModel scoringModel;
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
      final @Nullable TeiScoringModel scoringModel,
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
      final @Nullable TeiScoringModel scoringModel,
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

  /**
   * The second query the router passed ({@link FollowUp#SEARCH_REWRITE}): the small model's
   * standalone rewrite, searched beside {@link #searchText}.
   *
   * @return the query, or {@code null}
   */
  static @Nullable String rewriteText(final Query query) {
    final dev.langchain4j.rag.query.Metadata meta = query.metadata();
    if (meta == null || meta.invocationParameters() == null) return null;
    final Object rewrite = meta.invocationParameters().get(FollowUp.SEARCH_REWRITE);
    return rewrite instanceof String text && !text.isBlank() ? text : null;
  }

  /**
   * The earliest publish time the router passed ({@link FollowUp#PUBLISHED_SINCE}): a news question
   * keeps only chunks published since then.
   *
   * @return the time, or {@code null} for no date limit
   */
  static java.time.@Nullable Instant publishedSince(final Query query) {
    final dev.langchain4j.rag.query.Metadata meta = query.metadata();
    if (meta == null || meta.invocationParameters() == null) return null;
    return meta.invocationParameters().get(FollowUp.PUBLISHED_SINCE)
            instanceof java.time.Instant since
        ? since
        : null;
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
      final java.time.Instant since = publishedSince(query);
      log.info(
          "Qdrant retrieval: querying '{}' minScore={} maxResults={}{}{}",
          collectionName,
          minScore,
          maxResults,
          sources.isEmpty() ? "" : " sources=" + sources,
          since == null ? "" : " publishedSince=" + since);
      final List<ScoredSegment> hits =
          searcher.search(searchText, maxResults, minScore, sources, since);
      log.info(
          "Qdrant retrieval: got {} results — scores: {}",
          hits.size(),
          hits.stream().map(h -> String.format("%.4f", h.score())).toList());
      final String rewrite = rewriteText(query);
      final List<ScoredSegment> second =
          rewrite == null || rewrite.equals(searchText)
              ? List.of()
              : searcher.search(rewrite, maxResults, minScore, sources, since);
      if (!second.isEmpty()) {
        log.info(
            "Qdrant retrieval: the rewrite '{}' got {} results — scores: {}",
            rewrite,
            second.size(),
            second.stream().map(h -> String.format("%.4f", h.score())).toList());
      }
      span.tag("hits", hits.size() + second.size());
      final double best =
          Math.max(
              hits.isEmpty() ? 0 : hits.get(0).score(),
              second.isEmpty() ? 0 : second.get(0).score());
      // Ai-router#23: a prompt that isn't about the knowledge base gets nothing, and the
      // reranker isn't asked. Sources the client named are asked for on purpose: no gate.
      if (gateMinScore > 0 && sources.isEmpty() && best < gateMinScore) {
        log.info(
            "Qdrant retrieval: best score {} below the gate {} — nothing retrieved",
            hits.isEmpty() && second.isEmpty() ? "none" : String.format("%.4f", best),
            gateMinScore);
        net.blantz.airouter.feedback.RequestTrace.retrieved(0);
        return Collections.emptyList();
      }
      final List<Content> contents = hits.stream().map(h -> Content.from(h.segment())).toList();
      final List<Content> kept =
          second.isEmpty()
              ? applyReranking(contents, searchText)
              : bothLanes(
                  contents,
                  searchText,
                  second.stream().map(h -> Content.from(h.segment())).toList(),
                  java.util.Objects.requireNonNull(rewrite, "a second lane has a rewrite"));
      net.blantz.airouter.feedback.RequestTrace.retrieved(kept.size());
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

  /**
   * Two lanes, each reranked against its own query; a chunk both found keeps its better score, and
   * the best survivors of both are kept as one lane's would be. Without the reranker, the first
   * lane's chunks come first, then the second's.
   */
  List<Content> bothLanes(
      final List<Content> first,
      final String firstText,
      final List<Content> second,
      final String secondText) {
    if (scoringModel == null) return union(first, second, Integer.MAX_VALUE);
    final java.util.Map<String, Scored> best = new java.util.LinkedHashMap<>();
    try {
      for (final Scored scored : scored(first, firstText)) keep(best, scored);
      for (final Scored scored : scored(second, secondText)) keep(best, scored);
    } catch (TeiScoringModel.Unavailable e) {
      final int cap = maxSurvivors > 0 ? maxSurvivors : first.size() + second.size();
      log.info("Reranker: unavailable, keeping Qdrant's top {} of both lanes", cap);
      return union(first, second, cap);
    }
    List<Scored> filtered =
        best.values().stream()
            .filter(s -> s.score() >= rerankerMinScore)
            .sorted((a, b) -> Double.compare(b.score(), a.score()))
            .toList();
    if (maxSurvivors > 0 && filtered.size() > maxSurvivors) {
      filtered = filtered.subList(0, maxSurvivors);
    }
    log.info(
        "Reranker: {}/{} chunks of both lanes survived minScore={} (cap={})",
        filtered.size(),
        best.size(),
        rerankerMinScore,
        maxSurvivors > 0 ? maxSurvivors : "none");
    return filtered.stream().map(Scored::content).toList();
  }

  private record Scored(Content content, double score) {}

  private static void keep(final java.util.Map<String, Scored> best, final Scored scored) {
    best.merge(
        scored.content().textSegment().text(), scored, (a, b) -> a.score() >= b.score() ? a : b);
  }

  private static List<Content> union(
      final List<Content> first, final List<Content> second, final int cap) {
    final java.util.Map<String, Content> all = new java.util.LinkedHashMap<>();
    for (final Content c : first) all.putIfAbsent(c.textSegment().text(), c);
    for (final Content c : second) all.putIfAbsent(c.textSegment().text(), c);
    return all.values().stream().limit(cap).toList();
  }

  /** One lane's chunks with the reranker's scores against its query. */
  private List<Scored> scored(final List<Content> contents, final String queryText) {
    if (contents.isEmpty()) return List.of();
    final List<TextSegment> segments =
        contents.stream()
            .map(Content::textSegment)
            .map(QdrantDirectRetriever::withSummary)
            .toList();
    final long start = System.nanoTime();
    try (Spans.OpenSpan span =
        Spans.open("rag.rerank", "collection", collectionName).tag("candidates", segments.size())) {
      final List<Double> scores;
      try {
        scores =
            java.util.Objects.requireNonNull(scoringModel, "reranking needs a scoring model")
                .scoreAll(segments, queryText);
      } catch (TeiScoringModel.Unavailable e) {
        span.error(e);
        throw e;
      } finally {
        RouterMeters.rerank(collectionName, System.nanoTime() - start);
      }
      final List<Scored> out = new ArrayList<>();
      for (int i = 0; i < contents.size(); i++) out.add(new Scored(contents.get(i), scores.get(i)));
      return out;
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
        scores =
            java.util.Objects.requireNonNull(scoringModel, "reranking needs a scoring model")
                .scoreAll(segments, queryText);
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
    final String summary = segment.metadata().getString(net.blantz.rag.RagContract.SUMMARY);
    return summary == null || summary.isBlank()
        ? segment
        : TextSegment.from(summary.strip() + "\n" + segment.text(), segment.metadata());
  }
}
