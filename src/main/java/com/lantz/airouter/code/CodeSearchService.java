package com.lantz.airouter.code;

import com.lantz.airouter.config.RerankerConfig;
import com.lantz.airouter.rag.TeiScoringModel;
import com.lantz.rag.RagContract;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import io.qdrant.client.grpc.JsonWithInt.Value;
import io.qdrant.client.grpc.Points.ScoredPoint;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.stereotype.Service;

/**
 * Searches the code collection: embeds the question, asks Qdrant for the closest chunks (over-
 * fetching when the reranker is on, which then reorders them), and attaches what the repo's
 * knowledge graph says about each file — its layer, the files it uses, the files that use it and
 * its tests.
 */
@Service
@ConditionalOnBooleanProperty(name = "cluster.code-search.enabled", matchIfMissing = true)
public class CodeSearchService {

  /** Longest question embedded; a pasted file is cut here. */
  static final int MAX_QUERY_CHARS = 2000;

  /** Candidates fetched per wanted result when reranking. */
  private static final int RERANK_FACTOR = 3;

  /** Related files listed per hit. */
  private static final int RELATED = 6;

  /**
   * One search result.
   *
   * @param score the vector score, or the reranker's when reranked
   * @param repo repo name
   * @param path repo-relative path
   * @param language language
   * @param kind chunk kind
   * @param symbol symbol
   * @param startLine first line
   * @param endLine last line
   * @param summary the knowledge graph's summary, or empty
   * @param code the code
   * @param file the graph's view of the file
   */
  public record CodeHit(
      double score,
      String repo,
      String path,
      String language,
      String kind,
      String symbol,
      int startLine,
      int endLine,
      String summary,
      String code,
      CodeGraph.FileInfo file) {}

  private final CodeIndexStore store;
  private final CodeRepos repos;
  private final EmbeddingModel embeddingModel;
  private final TeiScoringModel reranker;

  /**
   * Creates the service.
   *
   * @param store the code collection
   * @param repos supplies each repo's knowledge graph
   * @param embeddingModel the model the collection was embedded with
   * @param rerankerConfig the reranker settings; reranking is used when enabled
   */
  @Autowired
  public CodeSearchService(
      final CodeIndexStore store,
      final CodeRepos repos,
      final EmbeddingModel embeddingModel,
      final RerankerConfig rerankerConfig) {
    this(store, repos, embeddingModel, reranker(rerankerConfig));
  }

  /**
   * Creates the service with a given reranker (tests).
   *
   * @param store the code collection
   * @param repos supplies each repo's knowledge graph
   * @param embeddingModel the embedding model
   * @param reranker the reranker, or {@code null} for none
   */
  CodeSearchService(
      final CodeIndexStore store,
      final CodeRepos repos,
      final EmbeddingModel embeddingModel,
      final TeiScoringModel reranker) {
    this.store = store;
    this.repos = repos;
    this.embeddingModel = embeddingModel;
    this.reranker = reranker;
  }

  private static TeiScoringModel reranker(final RerankerConfig config) {
    final String url = config.getBaseUrl();
    return config.isEnabled() && url != null && !url.isBlank()
        ? new TeiScoringModel(url, config.getTimeout())
        : null;
  }

  /**
   * Searches the code.
   *
   * @param query the question or code to look for
   * @param repo only this repo, or {@code null}/blank for all
   * @param includeTests whether test files may be returned
   * @param limit most results
   * @param minScore lowest vector score
   * @return the hits, best first
   * @throws ExecutionException if Qdrant fails
   * @throws InterruptedException if interrupted
   */
  public List<CodeHit> search(
      final String query,
      final String repo,
      final boolean includeTests,
      final int limit,
      final double minScore)
      throws ExecutionException, InterruptedException {
    return search(query, repo, includeTests, limit, minScore, true);
  }

  /**
   * {@link #search(String, String, boolean, int, double)}, with the reranker or without it (the
   * vector order, for the retrieval eval: Ai-router#13).
   *
   * @param query what to look for
   * @param repo only this repo, or {@code null}
   * @param includeTests whether test code may be returned
   * @param limit number of results
   * @param minScore vector score floor
   * @param rerank whether the reranker reorders the hits (when it's on)
   * @return the hits, best first
   * @throws ExecutionException if Qdrant fails
   * @throws InterruptedException if interrupted
   */
  public List<CodeHit> search(
      final String query,
      final String repo,
      final boolean includeTests,
      final int limit,
      final double minScore,
      final boolean rerank)
      throws ExecutionException, InterruptedException {
    final String text =
        query.length() > MAX_QUERY_CHARS ? query.substring(0, MAX_QUERY_CHARS) : query;
    final float[] vector = embeddingModel.embed(text).content().vector();
    final int fetch = reranker == null || !rerank ? limit : limit * RERANK_FACTOR;
    final String onlyRepo = repo == null || repo.isBlank() ? null : repo.strip();
    final List<CodeHit> hits = new ArrayList<>();
    for (final ScoredPoint point : store.search(vector, fetch, minScore, onlyRepo, includeTests)) {
      hits.add(hit(point.getScore(), point.getPayloadMap()));
    }
    return (rerank ? rerank(text, hits) : hits).stream().limit(limit).toList();
  }

  private List<CodeHit> rerank(final String query, final List<CodeHit> hits) {
    if (reranker == null || hits.size() < 2) return hits;
    final List<TextSegment> segments =
        hits.stream()
            .map(h -> TextSegment.from(h.symbol() + "\n" + h.summary() + "\n" + h.code()))
            .toList();
    final List<Double> scores;
    try {
      scores = reranker.scoreAll(segments, query);
    } catch (TeiScoringModel.Unavailable e) {
      return hits; // the vector order (Ai-router#12)
    }
    final List<CodeHit> reranked = new ArrayList<>(hits.size());
    for (int i = 0; i < hits.size(); i++) {
      final CodeHit h = hits.get(i);
      reranked.add(
          new CodeHit(
              scores.get(i),
              h.repo(),
              h.path(),
              h.language(),
              h.kind(),
              h.symbol(),
              h.startLine(),
              h.endLine(),
              h.summary(),
              h.code(),
              h.file()));
    }
    reranked.sort(Comparator.comparingDouble(CodeHit::score).reversed());
    return reranked;
  }

  private CodeHit hit(final double score, final Map<String, Value> payload) {
    final String repo = string(payload, CodeIndexStore.REPO);
    final String path = string(payload, CodeIndexStore.PATH);
    return new CodeHit(
        score,
        repo,
        path,
        string(payload, CodeIndexStore.LANGUAGE),
        string(payload, CodeIndexStore.KIND),
        string(payload, CodeIndexStore.SYMBOL),
        integer(payload, CodeIndexStore.START_LINE),
        integer(payload, CodeIndexStore.END_LINE),
        string(payload, CodeIndexStore.SUMMARY),
        string(payload, RagContract.TEXT_SEGMENT),
        repos.graph(repo).file(path));
  }

  private static String string(final Map<String, Value> payload, final String key) {
    final Value v = payload.get(key);
    return v == null ? "" : v.getStringValue();
  }

  private static int integer(final Map<String, Value> payload, final String key) {
    final Value v = payload.get(key);
    return v == null ? 0 : (int) v.getIntegerValue();
  }

  /**
   * Formats hits as Markdown: a heading per hit with its location, its summary and graph context,
   * then the code in a fenced block.
   *
   * @param query the question searched
   * @param hits the hits
   * @return the Markdown
   */
  public static String markdown(final String query, final List<CodeHit> hits) {
    if (hits.isEmpty()) return "No code in the index matched: " + query;
    final StringBuilder out = new StringBuilder();
    int n = 1;
    for (final CodeHit hit : hits) {
      out.append("### ").append(n++).append(". ").append(location(hit));
      out.append(String.format(" (score %.2f)%n", hit.score()));
      if (!hit.summary().isEmpty()) out.append(hit.summary()).append('\n');
      final CodeGraph.FileInfo file = hit.file();
      if (!file.layer().isEmpty()) out.append("- Layer: ").append(file.layer()).append('\n');
      related(out, "Uses", file.uses());
      related(out, "Used by", file.usedBy());
      related(out, "Tests", file.testedBy());
      out.append("```").append(hit.language()).append('\n').append(hit.code()).append("\n```\n\n");
    }
    return out.toString().stripTrailing();
  }

  /**
   * A hit's location: {@code repo/path:start-end — symbol}.
   *
   * @param hit the hit
   * @return its location
   */
  public static String location(final CodeHit hit) {
    return hit.repo()
        + "/"
        + hit.path()
        + ":"
        + hit.startLine()
        + "-"
        + hit.endLine()
        + " — "
        + hit.symbol();
  }

  private static void related(
      final StringBuilder out, final String label, final List<String> paths) {
    if (paths.isEmpty()) return;
    out.append("- ").append(label).append(": ");
    out.append(
        String.join(", ", paths.stream().limit(RELATED).map(CodeSearchService::name).toList()));
    if (paths.size() > RELATED) out.append(", … (").append(paths.size()).append(" in all)");
    out.append('\n');
  }

  private static String name(final String path) {
    return path.substring(path.lastIndexOf('/') + 1);
  }
}
