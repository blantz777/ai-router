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
package net.blantz.airouter.reference;

import dev.langchain4j.data.segment.TextSegment;
import io.qdrant.client.QdrantClient;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import net.blantz.airouter.code.TeiEmbedder;
import net.blantz.airouter.config.RerankerConfig;
import net.blantz.airouter.rag.TeiScoringModel;
import net.blantz.rag.CollectionAlias;
import net.blantz.rag.CollectionSearcher;
import net.blantz.rag.CollectionSpec;
import net.blantz.rag.QueryEmbedder;
import net.blantz.rag.RagContract;
import net.blantz.rag.ScoredSegment;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.ResolvableType;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;

/**
 * Searches the declared collection {@code reference} (ingest-watcher#12): language references and
 * release notes that ingest-watcher mirrors and embeds with Qwen3-Embedding-0.6B. The question is
 * embedded as a query for that model (its instruction line first, {@code
 * cluster.reference-search.embedder.query-prefix}) through the reranker service's {@code /embed},
 * the collection is searched through its alias, and the cross-encoder reorders the candidates, as
 * document search does.
 *
 * <p>The collection's declaration is read from the cluster file the router imports ({@code
 * cluster.rag.collections.<name>.*}, {@code cluster.rag.sources.*}): the lines ingest-watcher
 * writes by, not a copy.
 *
 * <p>It is asked for by name (the {@code search_reference} tool, {@code /api/reference/search});
 * chat never retrieves from it by itself. When it cannot answer (no declaration, no collection yet,
 * an empty collection, the embedding service or Qdrant out of reach) the result says so in plain
 * words: never an exception's text, and never a search of {@code documents} instead.
 */
@Service
public class ReferenceSearchService {

  private static final Logger log = LoggerFactory.getLogger(ReferenceSearchService.class);

  /** Most passages a caller may ask for. */
  public static final int MAX_LIMIT = 20;

  /** Longest question embedded; the rest is cut (the model reads about 1,000 tokens). */
  static final int MAX_QUERY_CHARS = 2_000;

  /** How a search ended. */
  public enum Outcome {
    /** The collection was searched; there may be no passage. */
    FOUND,
    /** The request cannot be answered as asked (no question, an unknown source). */
    REFUSED,
    /** The collection cannot be searched now; {@link Result#reason} says why. */
    NOT_AVAILABLE
  }

  /**
   * One passage.
   *
   * @param source the source it was mirrored from ({@code openjdk-jeps})
   * @param path the document's path in the mirror ({@code openjdk-jeps/jeps-395.html})
   * @param link the document's own address when the mirror recorded one, else empty
   * @param score the score that ranked it: the reranker's, else the vector score
   * @param vectorScore its vector score
   * @param text the passage
   */
  public record Passage(
      String source, String path, String link, double score, float vectorScore, String text) {}

  /**
   * What a search gave.
   *
   * @param outcome how it ended
   * @param reason why there is nothing, in plain words; empty when passages were found
   * @param collection the collection's name
   * @param reranked whether the cross-encoder ordered the passages
   * @param passages the passages, best first
   */
  public record Result(
      Outcome outcome, String reason, String collection, boolean reranked, List<Passage> passages) {

    /**
     * Whether the collection was searched.
     *
     * @return {@code false} when it could not be, or the request was refused
     */
    public boolean available() {
      return outcome == Outcome.FOUND;
    }
  }

  private final QdrantClient client;
  private final String name;
  private final @Nullable CollectionSpec spec;
  private final String declarationProblem;
  private final Set<String> sources;
  private final @Nullable QueryEmbedder queries;
  private final @Nullable TeiScoringModel reranker;
  private final int candidates;
  private final float minScore;

  /**
   * Creates the service.
   *
   * @param environment where the collection's declaration and its sources are read from
   * @param client the shared Qdrant client
   * @param properties the search settings
   * @param rerankerConfig the cross-encoder document search uses
   */
  @Autowired
  public ReferenceSearchService(
      final Environment environment,
      final QdrantClient client,
      final ReferenceSearchProperties properties,
      final RerankerConfig rerankerConfig) {
    this(
        client,
        properties,
        settings(environment, properties.getCollection()),
        sourcesOf(environment, properties.getCollection()),
        embedText(properties),
        rerankerConfig.isEnabled()
                && rerankerConfig.getBaseUrl() != null
                && !rerankerConfig.getBaseUrl().isBlank()
            ? new TeiScoringModel(rerankerConfig.getBaseUrl(), rerankerConfig.getTimeout())
            : null);
  }

  /** Creates the service from its parts (tests bring stand-ins). */
  ReferenceSearchService(
      final QdrantClient client,
      final ReferenceSearchProperties properties,
      final Map<String, String> declaration,
      final Collection<String> sources,
      final @Nullable Function<String, float[]> embedText,
      final @Nullable TeiScoringModel reranker) {
    this.client = client;
    this.name = properties.getCollection();
    this.sources = new TreeSet<>(sources);
    this.reranker = reranker;
    this.candidates = Math.max(1, properties.getCandidates());
    this.minScore = properties.getMinScore();
    this.queries =
        embedText == null
            ? null
            : QueryEmbedder.prefixed(properties.getEmbedder().getQueryPrefix(), embedText);
    CollectionSpec read = null;
    String problem = "";
    if (declaration.isEmpty()) {
      problem =
          "the collection '"
              + name
              + "' is not declared in cluster.properties (cluster.rag.collections."
              + name
              + ".*)";
    } else {
      try {
        read = CollectionSpec.fromSettings(name, declaration);
      } catch (IllegalArgumentException e) {
        problem = "the declaration in cluster.properties is not usable: " + e.getMessage();
      }
    }
    this.spec = read;
    this.declarationProblem = problem;
    if (read == null) {
      log.warn("ReferenceSearchService: search_reference is not available -- {}", problem);
    } else {
      log.info(
          "ReferenceSearchService: reading '{}' ({}; sources {})",
          read.alias(),
          read.describe(),
          this.sources);
    }
  }

  private static Map<String, String> settings(final Environment environment, final String name) {
    return Binder.get(environment)
        .bind("cluster.rag.collections." + name, Bindable.mapOf(String.class, String.class))
        .orElseGet(Map::of);
  }

  private static List<String> sourcesOf(final Environment environment, final String name) {
    final Bindable<Map<String, String>> type =
        Bindable.of(ResolvableType.forClassWithGenerics(Map.class, String.class, String.class));
    final List<String> mapped = new ArrayList<>();
    Binder.get(environment)
        .bind("cluster.rag.sources", type)
        .orElseGet(Map::of)
        .forEach(
            (source, collection) -> {
              if (name.equals(collection.strip())) mapped.add(source);
            });
    return mapped;
  }

  private static @Nullable Function<String, float[]> embedText(
      final ReferenceSearchProperties properties) {
    final String url = properties.getEmbedder().getUrl();
    if (url == null || url.isBlank()) return null;
    // No prefix in the client: the query instruction is put on by QueryEmbedder, in one place.
    final TeiEmbedder tei = new TeiEmbedder(url.strip(), "", properties.getEmbedder().getTimeout());
    return text -> tei.embedAll(List.of(text)).get(0);
  }

  /**
   * The sources mapped to the collection.
   *
   * @return their names, sorted
   */
  public List<String> sources() {
    return List.copyOf(sources);
  }

  /**
   * The collection's name.
   *
   * @return the plain name (the alias)
   */
  public String collection() {
    return name;
  }

  /**
   * Searches the collection.
   *
   * @param query the question
   * @param only the sources to search; empty searches every source
   * @param limit the most passages to return (1 to {@value #MAX_LIMIT})
   * @return the passages, or why there are none
   */
  public Result search(
      final @Nullable String query, final Collection<String> only, final int limit) {
    if (query == null || query.isBlank()) {
      return new Result(Outcome.REFUSED, "no question was given", name, false, List.of());
    }
    final CollectionSpec declared = spec;
    if (declared == null) return notAvailable(declarationProblem);
    final Set<String> wanted = new LinkedHashSet<>();
    for (final String source : only) {
      if (source != null && !source.isBlank()) wanted.add(source.strip());
    }
    final List<String> unknown = wanted.stream().filter(s -> !sources.contains(s)).toList();
    if (!unknown.isEmpty()) {
      return new Result(
          Outcome.REFUSED,
          "no such source in '"
              + name
              + "': "
              + String.join(", ", unknown)
              + "; its sources are "
              + String.join(", ", sources),
          name,
          false,
          List.of());
    }
    final QueryEmbedder embedder = queries;
    if (embedder == null) {
      return notAvailable(
          "no embedding service is set for it (cluster.reference-search.embedder.url)");
    }
    final Optional<String> target;
    try {
      target = CollectionAlias.target(client, declared);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return notAvailable("the search was interrupted");
    } catch (Exception e) {
      log.warn("ReferenceSearchService: Qdrant could not be asked -- {}", e.toString());
      return notAvailable("Qdrant could not be reached");
    }
    if (target.isEmpty()) {
      return notAvailable(
          "the collection '"
              + name
              + "' does not exist yet (ingest-watcher creates "
              + declared.collection()
              + " and its alias when it starts with the declaration)");
    }
    final float[] vector;
    try {
      final String asked =
          query.length() > MAX_QUERY_CHARS ? query.substring(0, MAX_QUERY_CHARS) : query;
      vector = embedder.embedQuery(asked.strip());
    } catch (RuntimeException e) {
      log.warn("ReferenceSearchService: the question could not be embedded -- {}", e.toString());
      return notAvailable("the embedding service (the reranker's /embed) could not be reached");
    }
    if (vector.length != declared.dimension()) {
      log.warn(
          "ReferenceSearchService: /embed answered with {} dimensions, {} is declared with {}",
          vector.length,
          name,
          declared.contractVersion());
      return notAvailable(
          "the embedding service answers with another model than '"
              + name
              + "' was embedded with ("
              + declared.model()
              + ")");
    }
    final List<ScoredSegment> found;
    final long points;
    try {
      found =
          new CollectionSearcher(client, declared, question -> vector)
              .search(query, candidates, minScore, wanted);
      points =
          found.isEmpty() ? client.getCollectionInfoAsync(target.get()).get().getPointsCount() : 1;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return notAvailable("the search was interrupted");
    } catch (Exception e) {
      log.warn("ReferenceSearchService: the search failed -- {}", e.toString());
      return notAvailable("Qdrant could not search the collection");
    }
    if (points == 0) {
      return notAvailable(
          "the collection '" + name + "' is empty: none of its sources has been ingested yet");
    }
    return ranked(query, found, Math.clamp(limit, 1, MAX_LIMIT));
  }

  private Result notAvailable(final String reason) {
    return new Result(Outcome.NOT_AVAILABLE, reason, name, false, List.of());
  }

  /** The candidates in the reranker's order, else the vector order; the first {@code limit}. */
  private Result ranked(final String query, final List<ScoredSegment> found, final int limit) {
    final List<Passage> passages = new ArrayList<>();
    boolean reranked = false;
    List<Double> scores = null;
    if (reranker != null && !found.isEmpty()) {
      try {
        scores = reranker.scoreAll(found.stream().map(ScoredSegment::segment).toList(), query);
        reranked = true;
      } catch (TeiScoringModel.Unavailable e) {
        // TeiScoringModel has logged it; the vector order stands (scores is still unset).
        log.debug("ReferenceSearchService: not reranked -- {}", e.getMessage());
      }
    }
    for (int i = 0; i < found.size(); i++) {
      final ScoredSegment hit = found.get(i);
      passages.add(passage(hit, scores == null ? hit.score() : scores.get(i)));
    }
    if (reranked) passages.sort(Comparator.comparingDouble(Passage::score).reversed());
    final List<Passage> best = List.copyOf(passages.subList(0, Math.min(limit, passages.size())));
    return new Result(
        Outcome.FOUND,
        best.isEmpty() ? "no passage matched the question" : "",
        name,
        reranked,
        best);
  }

  private static Passage passage(final ScoredSegment hit, final double score) {
    final TextSegment segment = hit.segment();
    return new Passage(
        text(segment, RagContract.SOURCE),
        text(segment, RagContract.PATH),
        text(segment, RagContract.LINK),
        score,
        hit.score(),
        segment.text());
  }

  private static String text(final TextSegment segment, final String key) {
    final String value = segment.metadata().getString(key);
    return value == null ? "" : value;
  }
}
