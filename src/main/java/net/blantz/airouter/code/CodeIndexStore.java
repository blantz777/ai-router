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

import static io.qdrant.client.ConditionFactory.match;
import static io.qdrant.client.ConditionFactory.matchKeyword;

import io.qdrant.client.QdrantClient;
import io.qdrant.client.WithPayloadSelectorFactory;
import io.qdrant.client.grpc.Collections.CreateCollection;
import io.qdrant.client.grpc.Collections.PayloadSchemaType;
import io.qdrant.client.grpc.Collections.VectorParams;
import io.qdrant.client.grpc.Collections.VectorsConfig;
import io.qdrant.client.grpc.Common.Filter;
import io.qdrant.client.grpc.JsonWithInt.Value;
import io.qdrant.client.grpc.Points.PointStruct;
import io.qdrant.client.grpc.Points.RetrievedPoint;
import io.qdrant.client.grpc.Points.ScoredPoint;
import io.qdrant.client.grpc.Points.ScrollPoints;
import io.qdrant.client.grpc.Points.ScrollResponse;
import io.qdrant.client.grpc.Points.SearchPoints;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import net.blantz.rag.CollectionCheck;
import net.blantz.rag.RagContract;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.stereotype.Component;

/**
 * The Qdrant side of code search: the code collection ({@code code_v3}: the code embedder's
 * vectors, cosine), one point per chunk.
 *
 * <p>Payload: {@code text_segment} (the code, so rag-common's decoder reads it like any chunk),
 * {@code repo}, {@code path}, {@code language}, {@code kind}, {@code symbol}, {@code start_line},
 * {@code end_line}, {@code test}, {@code summary} (from the knowledge graph) and {@code doc_hash}
 * (the file's content hash, to skip unchanged files). {@code repo} and {@code path} carry keyword
 * indexes and {@code test} a bool index.
 */
@Component
@ConditionalOnBooleanProperty(name = "cluster.code-search.enabled", matchIfMissing = true)
public class CodeIndexStore {

  private static final Logger log = LoggerFactory.getLogger(CodeIndexStore.class);

  /** Payload key: repo name. */
  public static final String REPO = "repo";

  /** Payload key: repo-relative path. */
  public static final String PATH = "path";

  /** Payload key: language. */
  public static final String LANGUAGE = "language";

  /** Payload key: chunk kind. */
  public static final String KIND = "kind";

  /** Payload key: symbol. */
  public static final String SYMBOL = "symbol";

  /** Payload key: first line. */
  public static final String START_LINE = "start_line";

  /** Payload key: last line. */
  public static final String END_LINE = "end_line";

  /** Payload key: whether the file is a test. */
  public static final String TEST = "test";

  /** Payload key: knowledge-graph summary. */
  public static final String SUMMARY = "summary";

  private static final int SCROLL_PAGE = 512;

  private final QdrantClient client;
  private final String collection;

  /**
   * Creates the store.
   *
   * @param client the shared Qdrant client
   * @param properties supplies the collection name
   */
  public CodeIndexStore(final QdrantClient client, final CodeSearchProperties properties) {
    this.client = client;
    this.collection = properties.getCollection();
  }

  /**
   * Returns the collection name.
   *
   * @return the collection
   */
  public String collection() {
    return collection;
  }

  /**
   * Creates the collection if it is missing, and its payload indexes (creating an existing index is
   * a no-op). An existing collection with other vector settings is logged as an error.
   *
   * @param dimension the embedding model's vector size
   * @throws ExecutionException if Qdrant rejects a request
   * @throws InterruptedException if interrupted while waiting
   */
  public void ensureCollection(final int dimension)
      throws ExecutionException, InterruptedException {
    if (client.collectionExistsAsync(collection).get()) {
      final String problem =
          CollectionCheck.mismatch(client.getCollectionInfoAsync(collection).get(), dimension);
      if (problem != null) {
        log.error(
            "Code search: collection '{}' does not match the model — {}", collection, problem);
      }
    } else {
      log.info("Code search: creating collection '{}' ({} dims)", collection, dimension);
      client
          .createCollectionAsync(
              CreateCollection.newBuilder()
                  .setCollectionName(collection)
                  .setVectorsConfig(
                      VectorsConfig.newBuilder()
                          .setParams(
                              VectorParams.newBuilder()
                                  .setSize(dimension)
                                  .setDistance(RagContract.DISTANCE)))
                  .build())
          .get();
    }
    for (final String field : List.of(REPO, PATH)) {
      client
          .createPayloadIndexAsync(
              collection, field, PayloadSchemaType.Keyword, null, true, null, null)
          .get();
    }
    client
        .createPayloadIndexAsync(collection, TEST, PayloadSchemaType.Bool, null, true, null, null)
        .get();
  }

  /**
   * Returns the content hash stored for each indexed file, by repo.
   *
   * @return repo name to (path to {@code doc_hash})
   * @throws ExecutionException if the scroll fails
   * @throws InterruptedException if interrupted while waiting
   */
  public Map<String, Map<String, String>> fileHashes()
      throws ExecutionException, InterruptedException {
    final Map<String, Map<String, String>> hashes = new HashMap<>();
    final ScrollPoints.Builder request =
        ScrollPoints.newBuilder()
            .setCollectionName(collection)
            .setLimit(SCROLL_PAGE)
            .setWithPayload(
                WithPayloadSelectorFactory.include(List.of(REPO, PATH, RagContract.DOC_HASH)));
    while (true) {
      final ScrollResponse response = client.scrollAsync(request.build()).get();
      for (final RetrievedPoint point : response.getResultList()) {
        final Map<String, Value> payload = point.getPayloadMap();
        final Value repo = payload.get(REPO);
        final Value path = payload.get(PATH);
        final Value hash = payload.get(RagContract.DOC_HASH);
        if (repo != null && path != null && hash != null) {
          hashes
              .computeIfAbsent(repo.getStringValue(), r -> new HashMap<>())
              .put(path.getStringValue(), hash.getStringValue());
        }
      }
      if (!response.hasNextPageOffset()) break;
      request.setOffset(response.getNextPageOffset());
    }
    return hashes;
  }

  /**
   * Every chunk in the collection, with its whole payload and no vector (the keyword index).
   *
   * @return the points
   * @throws ExecutionException if the scroll fails
   * @throws InterruptedException if interrupted while waiting
   */
  public List<RetrievedPoint> chunks() throws ExecutionException, InterruptedException {
    final List<RetrievedPoint> out = new ArrayList<>();
    final ScrollPoints.Builder request =
        ScrollPoints.newBuilder()
            .setCollectionName(collection)
            .setLimit(SCROLL_PAGE)
            .setWithPayload(WithPayloadSelectorFactory.enable(true));
    while (true) {
      final ScrollResponse response = client.scrollAsync(request.build()).get();
      out.addAll(response.getResultList());
      if (!response.hasNextPageOffset()) break;
      request.setOffset(response.getNextPageOffset());
    }
    return out;
  }

  /**
   * Replaces a file's points: writes {@code points}, then deletes the file's other points (none
   * deletes the file from the index). Writing first means a failure between the two leaves the old
   * and new points, not neither (Ai-router#24); the next pass cleans up.
   *
   * @param repo the repo name
   * @param path the file's repo-relative path
   * @param points the file's new points
   * @throws ExecutionException if Qdrant rejects a request
   * @throws InterruptedException if interrupted while waiting
   */
  public void replaceFile(final String repo, final String path, final List<PointStruct> points)
      throws ExecutionException, InterruptedException {
    if (points.isEmpty()) {
      client.deleteAsync(collection, fileFilter(repo, path)).get();
      return;
    }
    client.upsertAsync(collection, points).get();
    client
        .deleteAsync(
            collection,
            fileFilter(repo, path).toBuilder()
                .addMustNot(
                    io.qdrant.client.ConditionFactory.hasId(
                        points.stream().map(PointStruct::getId).toList()))
                .build())
        .get();
  }

  /**
   * Deletes every point of a repo (a repo no longer under the roots).
   *
   * @param repo the repo name
   * @throws ExecutionException if Qdrant rejects the request
   * @throws InterruptedException if interrupted while waiting
   */
  public void deleteRepo(final String repo) throws ExecutionException, InterruptedException {
    client
        .deleteAsync(collection, Filter.newBuilder().addMust(matchKeyword(REPO, repo)).build())
        .get();
  }

  /**
   * Searches the collection.
   *
   * @param vector the query vector
   * @param limit most points returned
   * @param minScore lowest score returned
   * @param repo only this repo, or {@code null} for all
   * @param includeTests whether test files may be returned
   * @return the hits with their payload, best first
   * @throws ExecutionException if the search fails
   * @throws InterruptedException if interrupted while waiting
   */
  public List<ScoredPoint> search(
      final float[] vector,
      final int limit,
      final double minScore,
      final @Nullable String repo,
      final boolean includeTests)
      throws ExecutionException, InterruptedException {
    final Filter.Builder filter = Filter.newBuilder();
    if (repo != null) filter.addMust(matchKeyword(REPO, repo));
    if (!includeTests) filter.addMustNot(match(TEST, true));
    final List<Float> values = new ArrayList<>(vector.length);
    for (final float v : vector) values.add(v);
    return client
        .searchAsync(
            SearchPoints.newBuilder()
                .setCollectionName(collection)
                .addAllVector(values)
                .setLimit(limit)
                .setScoreThreshold((float) minScore)
                .setFilter(filter)
                .setWithPayload(WithPayloadSelectorFactory.enable(true))
                .build())
        .get();
  }

  private static Filter fileFilter(final String repo, final String path) {
    return Filter.newBuilder()
        .addMust(matchKeyword(REPO, repo))
        .addMust(matchKeyword(PATH, path))
        .build();
  }
}
