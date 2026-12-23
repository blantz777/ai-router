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
package net.blantz.airouter.code;

import dev.langchain4j.data.segment.TextSegment;
import io.qdrant.client.grpc.JsonWithInt.Value;
import io.qdrant.client.grpc.Points.ScoredPoint;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import net.blantz.airouter.config.RerankerConfig;
import net.blantz.airouter.rag.TeiScoringModel;
import net.blantz.rag.RagContract;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.stereotype.Service;

/**
 * Searches the code collection in two lanes (cluster-build#26): the vector search (the code
 * embedder) and the keyword search ({@link CodeKeywordIndex}, BM25 over identifiers), each fetching
 * {@code rerank-candidates}, fused by reciprocal rank; the reranker then reorders the fused list's
 * first {@code rerank-candidates}. Each hit carries what the repo's knowledge graph says about its
 * file — its layer, the files it uses, the files that use it and its tests. Either lane may be
 * missing (keyword search off or not built yet; the embedding service down), and the reranker may
 * fail: the search then goes on with what it has.
 */
@Service
@ConditionalOnBooleanProperty(name = "cluster.code-search.enabled", matchIfMissing = true)
public class CodeSearchService {

  private static final Logger log = LoggerFactory.getLogger(CodeSearchService.class);

  /** Longest question embedded; a pasted file is cut here. */
  static final int MAX_QUERY_CHARS = 2000;

  /** Reciprocal-rank fusion's constant (the usual 60, as in step 1). */
  static final int RRF_K = 60;

  /** The language of the chunks {@code max-doc-hits} caps. */
  static final String DOC_LANGUAGE = "markdown";

  /** Related files listed per hit. */
  private static final int RELATED = 6;

  /**
   * One search result.
   *
   * @param score the reranker's score when reranked, else the vector score (0 for a hit only the
   *     keyword search found)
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

  /** Hits, and whether the reranker scored them. */
  private record Ranked(List<CodeHit> hits, boolean reranked) {}

  private final CodeIndexStore store;
  private final CodeRepos repos;
  private final CodeEmbedder embedder;
  private final @Nullable TeiScoringModel reranker;
  private final int candidates;
  private final int maxDocHits;
  private CodeKeywordIndex keywords;

  /**
   * Creates the service.
   *
   * @param store the code collection
   * @param repos supplies each repo's knowledge graph
   * @param embedder the model the collection was embedded with
   * @param rerankerConfig the reranker settings; reranking is used when enabled
   * @param properties supplies {@code rerank-candidates} and {@code max-doc-hits}
   */
  @Autowired
  public CodeSearchService(
      final CodeIndexStore store,
      final CodeRepos repos,
      final CodeEmbedder embedder,
      final RerankerConfig rerankerConfig,
      final CodeSearchProperties properties) {
    this(
        store,
        repos,
        embedder,
        reranker(rerankerConfig),
        properties.getRerankCandidates(),
        properties.getMaxDocHits());
  }

  /**
   * Creates the service with a given reranker (tests).
   *
   * @param store the code collection
   * @param repos supplies each repo's knowledge graph
   * @param embedder the embedder
   * @param reranker the reranker, or {@code null} for none
   * @param candidates what each lane fetches, and the reranker reorders
   * @param maxDocHits Markdown hits kept in place, or negative for no cap
   */
  CodeSearchService(
      final CodeIndexStore store,
      final CodeRepos repos,
      final CodeEmbedder embedder,
      final @Nullable TeiScoringModel reranker,
      final int candidates,
      final int maxDocHits) {
    this.store = store;
    this.repos = repos;
    this.embedder = embedder;
    this.reranker = reranker;
    this.candidates = Math.max(1, candidates);
    this.maxDocHits = maxDocHits;
  }

  /**
   * The keyword lane; without it the search is the vector search alone.
   *
   * @param keywords the keyword index
   */
  @Autowired(required = false)
  public void setKeywordIndex(final CodeKeywordIndex keywords) {
    this.keywords = keywords;
  }

  static @Nullable TeiScoringModel reranker(final RerankerConfig config) {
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
   * @param minScore lowest vector score of the vector lane's hits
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
   * fused order, for the retrieval eval: Ai-router#13).
   *
   * @param query what to look for
   * @param repo only this repo, or {@code null}
   * @param includeTests whether test code may be returned
   * @param limit number of results
   * @param minScore vector score floor of the vector lane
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
    return ranked(query, repo, includeTests, limit, minScore, rerank).hits().stream()
        .limit(limit)
        .toList();
  }

  /**
   * Code for an agent's prompt, without test code: only hits that clear a bar, so an unrelated
   * prompt gets none. The bar is the reranker's score when it scored the hits; otherwise the vector
   * score, which a hit only the keyword search found never clears.
   *
   * @param query the prompt
   * @param repo only this repo, or {@code null}
   * @param limit most hits
   * @param candidateMinScore vector score floor of the vector lane
   * @param minVectorScore the bar without the reranker
   * @param minRerankScore the bar with it
   * @return the hits, best first
   * @throws ExecutionException if Qdrant fails
   * @throws InterruptedException if interrupted
   */
  public List<CodeHit> contextSearch(
      final String query,
      final @Nullable String repo,
      final int limit,
      final double candidateMinScore,
      final double minVectorScore,
      final double minRerankScore)
      throws ExecutionException, InterruptedException {
    final Ranked ranked = ranked(query, repo, false, limit, candidateMinScore, true);
    final double bar = ranked.reranked() ? minRerankScore : minVectorScore;
    return ranked.hits().stream().filter(h -> h.score() >= bar).limit(limit).toList();
  }

  private Ranked ranked(
      final String query,
      final @Nullable String repo,
      final boolean includeTests,
      final int limit,
      final double minScore,
      final boolean rerank)
      throws ExecutionException, InterruptedException {
    final String text =
        query.length() > MAX_QUERY_CHARS ? query.substring(0, MAX_QUERY_CHARS) : query;
    final String onlyRepo = repo == null || repo.isBlank() ? null : repo.strip();
    final int fetch = Math.max(limit, candidates);
    final Map<String, CodeHit> byId = new LinkedHashMap<>();
    final Map<String, Double> fused = new HashMap<>();
    int rank = 1;
    for (final ScoredPoint point : vectorLane(text, fetch, minScore, onlyRepo, includeTests)) {
      final String id = id(point);
      byId.put(id, hit(point.getScore(), point.getPayloadMap()));
      fused.merge(id, 1.0 / (RRF_K + rank++), Double::sum);
    }
    if (keywords != null) {
      rank = 1;
      for (final CodeKeywordIndex.Match m : keywords.search(text, fetch, onlyRepo, includeTests)) {
        byId.computeIfAbsent(m.id(), k -> hit(0, m.payload()));
        fused.merge(m.id(), 1.0 / (RRF_K + rank++), Double::sum);
      }
    }
    final List<String> order = new ArrayList<>(byId.keySet());
    order.sort(Comparator.comparingDouble(fused::get).reversed());
    final List<CodeHit> hits = new ArrayList<>(order.size());
    for (final String id : order) hits.add(byId.get(id));
    final Ranked ranked =
        rerank ? rerank(text, hits.size() > fetch ? hits.subList(0, fetch) : hits) : null;
    return ranked == null
        ? new Ranked(capDocs(hits), false)
        : new Ranked(capDocs(ranked.hits()), ranked.reranked());
  }

  /**
   * Moves the Markdown hits past the first {@code maxDocHits} behind all the others, each group
   * keeping its order.
   */
  private List<CodeHit> capDocs(final List<CodeHit> hits) {
    if (maxDocHits < 0) return hits;
    final List<CodeHit> kept = new ArrayList<>(hits.size());
    final List<CodeHit> moved = new ArrayList<>();
    int docs = 0;
    for (final CodeHit h : hits) {
      if (DOC_LANGUAGE.equals(h.language()) && docs++ >= maxDocHits) moved.add(h);
      else kept.add(h);
    }
    kept.addAll(moved);
    return kept;
  }

  /** The vector lane, or nothing when the question can't be embedded (the service is down). */
  private List<ScoredPoint> vectorLane(
      final String text,
      final int fetch,
      final double minScore,
      final @Nullable String repo,
      final boolean includeTests)
      throws ExecutionException, InterruptedException {
    final float[] vector;
    try {
      vector = embedder.embedQuery(text);
    } catch (RuntimeException e) {
      log.warn("Code search: cannot embed the question, keyword search only — {}", e.getMessage());
      return List.of();
    }
    return store.search(vector, fetch, minScore, repo, includeTests);
  }

  private static String id(final ScoredPoint point) {
    return point.getId().hasUuid()
        ? point.getId().getUuid()
        : Long.toString(point.getId().getNum());
  }

  private Ranked rerank(final String query, final List<CodeHit> hits) {
    if (reranker == null || hits.isEmpty()) return new Ranked(hits, false);
    final List<TextSegment> segments =
        hits.stream()
            .map(h -> TextSegment.from(h.symbol() + "\n" + h.summary() + "\n" + h.code()))
            .toList();
    final List<Double> scores;
    try {
      scores = reranker.scoreAll(segments, query);
    } catch (TeiScoringModel.Unavailable e) {
      return new Ranked(hits, false); // the fused order (Ai-router#12)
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
    return new Ranked(reranked, true);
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
