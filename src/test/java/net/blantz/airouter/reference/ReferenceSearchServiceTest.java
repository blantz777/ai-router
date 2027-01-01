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

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.common.util.concurrent.Futures;
import io.qdrant.client.QdrantClient;
import io.qdrant.client.grpc.Collections.AliasDescription;
import io.qdrant.client.grpc.Collections.CollectionInfo;
import io.qdrant.client.grpc.JsonWithInt.Value;
import io.qdrant.client.grpc.Points.ScoredPoint;
import io.qdrant.client.grpc.Points.SearchPoints;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import net.blantz.airouter.config.RerankerConfig;
import net.blantz.airouter.rag.TeiScoringModel;
import net.blantz.airouter.reference.ReferenceSearchService.Outcome;
import net.blantz.airouter.reference.ReferenceSearchService.Result;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.env.MockEnvironment;

/** The reference search with stand-ins for Qdrant, the embedding service and the reranker. */
class ReferenceSearchServiceTest {

  private static final Map<String, String> DECLARED =
      Map.of("version", "1", "model", "Qwen3-Embedding-0.6B", "dimension", "3");
  private static final List<String> SOURCES = List.of("python-peps", "openjdk-jeps");

  private final QdrantClient client = mock(QdrantClient.class);
  private final TeiScoringModel reranker = mock(TeiScoringModel.class);
  private final List<String> embedded = new ArrayList<>();
  private final ReferenceSearchProperties properties = new ReferenceSearchProperties();

  /** The stand-in embedding service: records what it is sent, answers with three numbers. */
  private Function<String, float[]> embedText =
      text -> {
        embedded.add(text);
        return new float[] {0.1f, 0.2f, 0.3f};
      };

  ReferenceSearchServiceTest() {
    properties.getEmbedder().setQueryPrefix("Instruct: find reference passages\nQuery: ");
  }

  @AfterEach
  void clearInterrupt() {
    Thread.interrupted();
  }

  private ReferenceSearchService service() {
    return new ReferenceSearchService(client, properties, DECLARED, SOURCES, embedText, reranker);
  }

  private void alias(final String collection) {
    when(client.listAliasesAsync())
        .thenReturn(
            Futures.immediateFuture(
                collection == null
                    ? List.of()
                    : List.of(
                        AliasDescription.newBuilder()
                            .setAliasName("reference")
                            .setCollectionName(collection)
                            .build())));
  }

  private void hits(final ScoredPoint... points) {
    when(client.searchAsync(any(SearchPoints.class)))
        .thenReturn(Futures.immediateFuture(List.of(points)));
  }

  private void pointsIn(final String collection, final long count) {
    when(client.getCollectionInfoAsync(collection))
        .thenReturn(
            Futures.immediateFuture(CollectionInfo.newBuilder().setPointsCount(count).build()));
  }

  private static ScoredPoint point(
      final float score, final String source, final String path, final String text) {
    return ScoredPoint.newBuilder()
        .setScore(score)
        .putPayload("text_segment", Value.newBuilder().setStringValue(text).build())
        .putPayload("source", Value.newBuilder().setStringValue(source).build())
        .putPayload("path", Value.newBuilder().setStringValue(path).build())
        .build();
  }

  private SearchPoints searched() {
    final ArgumentCaptor<SearchPoints> request = ArgumentCaptor.forClass(SearchPoints.class);
    verify(client).searchAsync(request.capture());
    return request.getValue();
  }

  @Test
  void theQuestionIsEmbeddedAsAQuerySearchedThroughTheAliasAndReranked() {
    alias("reference_v1");
    hits(
        point(0.71f, "openjdk-jeps", "openjdk-jeps/jeps-359.html", "JEP 359: Records (Preview)"),
        point(0.69f, "openjdk-jeps", "openjdk-jeps/jeps-395.html", "JEP 395: Records, final"));
    when(reranker.scoreAll(anyList(), anyString())).thenReturn(List.of(0.31, 0.97));

    final Result result = service().search("which JEP made records final", List.of(), 5);

    assertThat(result.outcome()).isEqualTo(Outcome.FOUND);
    assertThat(result.available()).isTrue();
    assertThat(result.reason()).isEmpty();
    assertThat(result.collection()).isEqualTo("reference");
    assertThat(result.reranked()).isTrue();
    assertThat(result.passages())
        .extracting(ReferenceSearchService.Passage::path)
        .containsExactly("openjdk-jeps/jeps-395.html", "openjdk-jeps/jeps-359.html");
    final ReferenceSearchService.Passage best = result.passages().get(0);
    assertThat(best.source()).isEqualTo("openjdk-jeps");
    assertThat(best.score()).isEqualTo(0.97);
    assertThat(best.vectorScore()).isEqualTo(0.69f);
    assertThat(best.text()).isEqualTo("JEP 395: Records, final");
    assertThat(best.link()).isEmpty();
    // The instruction line first: a question is never embedded the way a chunk is.
    assertThat(embedded)
        .containsExactly("Instruct: find reference passages\nQuery: which JEP made records final");
    final SearchPoints request = searched();
    assertThat(request.getCollectionName()).isEqualTo("reference");
    assertThat(request.getVectorList()).containsExactly(0.1f, 0.2f, 0.3f);
    assertThat(request.getLimit()).isEqualTo(20);
    assertThat(request.hasFilter()).isFalse();
    verify(reranker)
        .scoreAll(anyList(), org.mockito.ArgumentMatchers.eq("which JEP made records final"));
  }

  @Test
  void sourcesNarrowTheSearchAndTheLimitCutsTheList() {
    alias("reference_v1");
    hits(
        point(0.9f, "python-peps", "python-peps/peps/pep-0008.rst", "PEP 8"),
        point(0.8f, "python-peps", "python-peps/peps/pep-0020.rst", "PEP 20"),
        point(0.7f, "python-peps", "python-peps/peps/pep-0257.rst", "PEP 257"));
    when(reranker.scoreAll(anyList(), anyString())).thenReturn(List.of(0.5, 0.9, 0.7));

    final Result result =
        service()
            .search("style", java.util.Arrays.asList(" python-peps ", "", null, "python-peps"), 2);

    assertThat(result.passages())
        .extracting(ReferenceSearchService.Passage::text)
        .containsExactly("PEP 20", "PEP 257");
    final SearchPoints request = searched();
    assertThat(request.getFilter().getMust(0).getField().getKey()).isEqualTo("source");
    assertThat(request.getFilter().getMust(0).getField().getMatch().getKeywords().getStringsList())
        .containsExactly("python-peps");
  }

  @Test
  void theLimitIsKeptBetweenOneAndTheMost() {
    alias("reference_v1");
    final ScoredPoint[] many = new ScoredPoint[25];
    for (int i = 0; i < many.length; i++)
      many[i] = point(0.9f - i / 100f, "openjdk-jeps", "p" + i, "t" + i);
    hits(many);
    final ReferenceSearchService vectorOnly =
        new ReferenceSearchService(client, properties, DECLARED, SOURCES, embedText, null);

    assertThat(vectorOnly.search("q", List.of(), 0).passages()).hasSize(1);
    assertThat(vectorOnly.search("q", List.of(), 500).passages()).hasSize(20);
    final Result unranked = vectorOnly.search("q", List.of(), 3);
    assertThat(unranked.reranked()).isFalse();
    assertThat(unranked.passages())
        .extracting(ReferenceSearchService.Passage::text)
        .containsExactly("t0", "t1", "t2");
    assertThat(unranked.passages().get(0).score()).isEqualTo((double) 0.9f);
  }

  @Test
  void aPassageCarriesItsLinkWhenTheMirrorRecordedOne() {
    alias("reference_v1");
    hits(
        ScoredPoint.newBuilder()
            .setScore(0.5f)
            .putPayload("text_segment", Value.newBuilder().setStringValue("news").build())
            .putPayload("link", Value.newBuilder().setStringValue("https://example.org/a").build())
            .build());
    when(reranker.scoreAll(anyList(), anyString())).thenReturn(List.of(0.6));

    final ReferenceSearchService.Passage only =
        service().search("q", List.of(), 5).passages().get(0);

    assertThat(only.link()).isEqualTo("https://example.org/a");
    assertThat(only.source()).isEmpty();
    assertThat(only.path()).isEmpty();
  }

  @Test
  void whenTheRerankerIsOutOfReachTheVectorOrderStandsAndTheResultSaysSo() {
    alias("reference_v1");
    // Qdrant's own order is kept as it came, whatever the scores say.
    hits(point(0.6f, "openjdk-jeps", "a", "first"), point(0.8f, "openjdk-jeps", "b", "second"));
    when(reranker.scoreAll(anyList(), anyString()))
        .thenThrow(new TeiScoringModel.Unavailable("reranker failed", null));

    final Result result = service().search("q", List.of(), 5);

    assertThat(result.available()).isTrue();
    assertThat(result.reranked()).isFalse();
    assertThat(result.passages())
        .extracting(ReferenceSearchService.Passage::text)
        .containsExactly("first", "second");
    assertThat(result.passages().get(1).score()).isEqualTo((double) 0.8f);
  }

  @Test
  void aCollectionThatIsNotDeclaredIsNotAvailableAndNothingIsAsked() {
    final ReferenceSearchService undeclared =
        new ReferenceSearchService(client, properties, Map.of(), List.of(), embedText, reranker);

    final Result result = undeclared.search("q", List.of(), 5);

    assertThat(result.outcome()).isEqualTo(Outcome.NOT_AVAILABLE);
    assertThat(result.available()).isFalse();
    assertThat(result.reason())
        .isEqualTo(
            "the collection 'reference' is not declared in cluster.properties"
                + " (cluster.rag.collections.reference.*)");
    assertThat(result.passages()).isEmpty();
    assertThat(embedded).isEmpty();
    verify(client, never()).listAliasesAsync();
    verify(client, never()).searchAsync(any(SearchPoints.class));
  }

  @Test
  void anUnusableDeclarationIsNotAvailableWithWhatIsWrong() {
    final ReferenceSearchService broken =
        new ReferenceSearchService(
            client, properties, Map.of("version", "1", "model", "m"), SOURCES, embedText, reranker);

    final Result result = broken.search("q", List.of(), 5);

    assertThat(result.outcome()).isEqualTo(Outcome.NOT_AVAILABLE);
    assertThat(result.reason())
        .startsWith("the declaration in cluster.properties is not usable: ")
        .contains("dimension 0");
  }

  @Test
  void aCollectionThatDoesNotExistYetIsNotAvailableAndDocumentsIsNeverSearchedInstead() {
    alias(null);

    final Result result = service().search("q", List.of(), 5);

    assertThat(result.outcome()).isEqualTo(Outcome.NOT_AVAILABLE);
    assertThat(result.reason())
        .isEqualTo(
            "the collection 'reference' does not exist yet (ingest-watcher creates reference_v1"
                + " and its alias when it starts with the declaration)");
    assertThat(embedded).isEmpty();
    verify(client, never()).searchAsync(any(SearchPoints.class));
  }

  @Test
  void anEmptyCollectionIsNotAvailableButNoMatchInAFilledOneIsAnAnswer() {
    alias("reference_v1");
    hits();
    pointsIn("reference_v1", 0);

    final Result empty = service().search("q", List.of(), 5);

    assertThat(empty.outcome()).isEqualTo(Outcome.NOT_AVAILABLE);
    assertThat(empty.reason())
        .isEqualTo(
            "the collection 'reference' is empty: none of its sources has been ingested yet");

    pointsIn("reference_v1", 23_200);
    final Result nothing = service().search("q", List.of(), 5);
    assertThat(nothing.outcome()).isEqualTo(Outcome.FOUND);
    assertThat(nothing.passages()).isEmpty();
    assertThat(nothing.reason()).isEqualTo("no passage matched the question");
    verify(reranker, never()).scoreAll(anyList(), anyString());
  }

  @Test
  void theCountIsReadFromTheCollectionTheAliasNames() {
    alias("reference_v7");
    hits();
    pointsIn("reference_v7", 0);

    assertThat(service().search("q", List.of(), 5).outcome()).isEqualTo(Outcome.NOT_AVAILABLE);
    verify(client).getCollectionInfoAsync("reference_v7");
  }

  @Test
  void anEmbeddingServiceThatIsDownIsNotAvailableWithoutItsErrorText() {
    alias("reference_v1");
    embedText =
        text -> {
          throw new IllegalStateException("embedding service failed: java.net.ConnectException");
        };

    final Result result = service().search("q", List.of(), 5);

    assertThat(result.outcome()).isEqualTo(Outcome.NOT_AVAILABLE);
    assertThat(result.reason())
        .isEqualTo("the embedding service (the reranker's /embed) could not be reached")
        .doesNotContain("Exception");
    verify(client, never()).searchAsync(any(SearchPoints.class));
  }

  @Test
  void anEmbeddingServiceOnAnotherModelIsNotAvailable() {
    alias("reference_v1");
    embedText = text -> new float[] {1f, 2f};

    final Result result = service().search("q", List.of(), 5);

    assertThat(result.outcome()).isEqualTo(Outcome.NOT_AVAILABLE);
    assertThat(result.reason())
        .isEqualTo(
            "the embedding service answers with another model than 'reference' was embedded with"
                + " (Qwen3-Embedding-0.6B)");
    verify(client, never()).searchAsync(any(SearchPoints.class));
  }

  @Test
  void noEmbeddingServiceSetIsNotAvailableAndNamesTheSetting() {
    final ReferenceSearchService none =
        new ReferenceSearchService(client, properties, DECLARED, SOURCES, null, reranker);

    assertThat(none.search("q", List.of(), 5).reason())
        .isEqualTo("no embedding service is set for it (cluster.reference-search.embedder.url)");
    verify(client, never()).listAliasesAsync();
  }

  @Test
  void qdrantOutOfReachIsNotAvailableWithoutItsErrorText() {
    when(client.listAliasesAsync())
        .thenReturn(
            Futures.immediateFailedFuture(new IllegalStateException("UNAVAILABLE: io exception")));

    final Result down = service().search("q", List.of(), 5);
    assertThat(down.outcome()).isEqualTo(Outcome.NOT_AVAILABLE);
    assertThat(down.reason()).isEqualTo("Qdrant could not be reached");

    alias("reference_v1");
    when(client.searchAsync(any(SearchPoints.class)))
        .thenReturn(Futures.immediateFailedFuture(new IllegalStateException("deadline exceeded")));
    final Result failed = service().search("q", List.of(), 5);
    assertThat(failed.outcome()).isEqualTo(Outcome.NOT_AVAILABLE);
    assertThat(failed.reason()).isEqualTo("Qdrant could not search the collection");
  }

  @Test
  void anInterruptedSearchKeepsTheInterrupt() {
    // Futures that never finish: waiting on one with the interrupt set throws at once.
    when(client.listAliasesAsync())
        .thenReturn(com.google.common.util.concurrent.SettableFuture.create());

    Thread.currentThread().interrupt();
    assertThat(service().search("q", List.of(), 5).reason())
        .isEqualTo("the search was interrupted");
    assertThat(Thread.interrupted()).isTrue();

    alias("reference_v1");
    when(client.searchAsync(any(SearchPoints.class)))
        .thenReturn(com.google.common.util.concurrent.SettableFuture.create());
    final ReferenceSearchService interruptedAtSearch =
        new ReferenceSearchService(
            client,
            properties,
            DECLARED,
            SOURCES,
            text -> {
              Thread.currentThread().interrupt();
              return new float[] {0.1f, 0.2f, 0.3f};
            },
            reranker);

    assertThat(interruptedAtSearch.search("q", List.of(), 5).reason())
        .isEqualTo("the search was interrupted");
    assertThat(Thread.interrupted()).isTrue();
  }

  @Test
  void aRequestWithoutAQuestionOrWithAnUnknownSourceIsRefused() {
    for (final String blank : new String[] {null, "", "   "}) {
      final Result result = service().search(blank, List.of(), 5);
      assertThat(result.outcome()).isEqualTo(Outcome.REFUSED);
      assertThat(result.reason()).isEqualTo("no question was given");
    }

    final Result unknown = service().search("q", List.of("openjdk-jeps", "npr", "bbc"), 5);
    assertThat(unknown.outcome()).isEqualTo(Outcome.REFUSED);
    assertThat(unknown.available()).isFalse();
    assertThat(unknown.reason())
        .isEqualTo(
            "no such source in 'reference': npr, bbc; its sources are openjdk-jeps, python-peps");
    verify(client, never()).listAliasesAsync();
  }

  @Test
  void aVeryLongQuestionIsCutBeforeItIsEmbedded() {
    alias("reference_v1");
    hits(point(0.5f, "openjdk-jeps", "a", "t"));
    when(reranker.scoreAll(anyList(), anyString())).thenReturn(List.of(0.5));
    final String exactly = "x".repeat(ReferenceSearchService.MAX_QUERY_CHARS);

    service().search(exactly, List.of(), 1);
    service().search(exactly + "yyy", List.of(), 1);
    service().search("  padded  ", List.of(), 1);

    final String prefix = "Instruct: find reference passages\nQuery: ";
    assertThat(embedded).containsExactly(prefix + exactly, prefix + exactly, prefix + "padded");
  }

  @Test
  void theServiceReadsTheDeclarationAndItsSourcesFromTheClusterProperties() {
    final MockEnvironment env =
        new MockEnvironment()
            .withProperty("cluster.rag.collections.reference.version", "2")
            .withProperty("cluster.rag.collections.reference.model", "Qwen3-Embedding-0.6B")
            .withProperty("cluster.rag.collections.reference.dimension", "1024")
            .withProperty("cluster.rag.collections.other.version", "1")
            .withProperty("cluster.rag.sources.openjdk-jeps", "reference")
            .withProperty("cluster.rag.sources.mdn-javascript", " reference ")
            .withProperty("cluster.rag.sources.notes", "other");
    final RerankerConfig rerankerConfig = new RerankerConfig();
    rerankerConfig.setEnabled(true);
    rerankerConfig.setBaseUrl("http://127.0.0.1:1");
    properties.getEmbedder().setUrl(" http://127.0.0.1:1 ");
    alias(null);

    final ReferenceSearchService wired =
        new ReferenceSearchService(env, client, properties, rerankerConfig);

    assertThat(wired.collection()).isEqualTo("reference");
    assertThat(wired.sources()).containsExactly("mdn-javascript", "openjdk-jeps");
    // declared and with an embedding service set: it gets as far as asking Qdrant for the alias
    assertThat(wired.search("q", List.of(), 5).reason()).contains("creates reference_v2");
  }

  @Test
  void withoutADeclarationOrAnEmbedderInThePropertiesItIsNotAvailable() {
    final RerankerConfig off = new RerankerConfig();
    final ReferenceSearchService bare =
        new ReferenceSearchService(new MockEnvironment(), client, properties, off);
    assertThat(bare.sources()).isEmpty();
    assertThat(bare.search("q", List.of(), 5).reason()).contains("is not declared");

    final MockEnvironment env =
        new MockEnvironment()
            .withProperty("cluster.rag.collections.reference.version", "1")
            .withProperty("cluster.rag.collections.reference.model", "m")
            .withProperty("cluster.rag.collections.reference.dimension", "8");
    for (final String url : new String[] {"", "  ", null}) {
      properties.getEmbedder().setUrl(url);
      final RerankerConfig partly = new RerankerConfig();
      partly.setEnabled(true);
      partly.setBaseUrl(url);
      assertThat(
              new ReferenceSearchService(env, client, properties, partly)
                  .search("q", List.of(), 5)
                  .reason())
          .contains("no embedding service is set");
    }
  }

  /** A stand-in for the reranker service on the loopback address: /embed and /rerank. */
  private com.sun.net.httpserver.HttpServer service;

  private final List<String> embedBodies = new java.util.concurrent.CopyOnWriteArrayList<>();
  private final List<String> rerankBodies = new java.util.concurrent.CopyOnWriteArrayList<>();

  private String startService() throws Exception {
    service =
        com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
    service.createContext("/embed", exchange -> answer(exchange, embedBodies, "[[0.1,0.2,0.3]]"));
    service.createContext(
        "/rerank",
        exchange ->
            answer(
                exchange,
                rerankBodies,
                "[{\"index\":0,\"score\":0.2},{\"index\":1,\"score\":0.9}]"));
    service.start();
    return "http://127.0.0.1:" + service.getAddress().getPort();
  }

  private static void answer(
      final com.sun.net.httpserver.HttpExchange exchange,
      final List<String> seen,
      final String body)
      throws java.io.IOException {
    seen.add(
        new String(
            exchange.getRequestBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
    final byte[] out = body.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    exchange.sendResponseHeaders(200, out.length);
    exchange.getResponseBody().write(out);
    exchange.close();
  }

  @AfterEach
  void stopService() {
    if (service != null) service.stop(0);
  }

  private MockEnvironment declaredEnvironment() {
    return new MockEnvironment()
        .withProperty("cluster.rag.collections.reference.version", "1")
        .withProperty("cluster.rag.collections.reference.model", "Qwen3-Embedding-0.6B")
        .withProperty("cluster.rag.collections.reference.dimension", "3")
        .withProperty("cluster.rag.sources.openjdk-jeps", "reference");
  }

  @Test
  void asWiredItEmbedsThroughTheServicesEmbedAndReranksThroughItsRerank() throws Exception {
    final String url = startService();
    properties.getEmbedder().setUrl(url + "/");
    final RerankerConfig rerankerConfig = new RerankerConfig();
    rerankerConfig.setEnabled(true);
    rerankerConfig.setBaseUrl(url);
    alias("reference_v1");
    hits(point(0.8f, "openjdk-jeps", "a", "first"), point(0.7f, "openjdk-jeps", "b", "second"));

    final Result result =
        new ReferenceSearchService(declaredEnvironment(), client, properties, rerankerConfig)
            .search("records", List.of(), 5);

    assertThat(result.reranked()).isTrue();
    assertThat(result.passages())
        .extracting(ReferenceSearchService.Passage::text)
        .containsExactly("second", "first");
    assertThat(result.passages().get(0).score()).isEqualTo(0.9);
    // one input: the instruction line, then the question (the client adds no prefix of its own)
    final com.fasterxml.jackson.databind.JsonNode sent =
        new com.fasterxml.jackson.databind.ObjectMapper().readTree(embedBodies.get(0));
    assertThat(sent.path("inputs")).hasSize(1);
    assertThat(sent.path("inputs").get(0).asText())
        .isEqualTo("Instruct: find reference passages\nQuery: records");
    assertThat(rerankBodies).singleElement().asString().contains("\"query\":\"records\"");
    assertThat(searched().getVectorList()).containsExactly(0.1f, 0.2f, 0.3f);
  }

  @Test
  void asWiredTheRerankerIsUsedOnlyWhenItIsOnAndHasAnAddress() throws Exception {
    final String url = startService();
    properties.getEmbedder().setUrl(url);
    alias("reference_v1");
    hits(point(0.8f, "openjdk-jeps", "a", "first"), point(0.7f, "openjdk-jeps", "b", "second"));

    final RerankerConfig off = new RerankerConfig();
    off.setEnabled(false);
    off.setBaseUrl(url);
    final RerankerConfig noAddress = new RerankerConfig();
    noAddress.setEnabled(true);
    noAddress.setBaseUrl(" ");
    final RerankerConfig nullAddress = new RerankerConfig();
    nullAddress.setEnabled(true);
    nullAddress.setBaseUrl(null);

    for (final RerankerConfig config : List.of(off, noAddress, nullAddress)) {
      final Result result =
          new ReferenceSearchService(declaredEnvironment(), client, properties, config)
              .search("records", List.of(), 5);
      assertThat(result.available()).isTrue();
      assertThat(result.reranked()).isFalse();
      assertThat(result.passages())
          .extracting(ReferenceSearchService.Passage::text)
          .containsExactly("first", "second");
    }
    assertThat(rerankBodies).isEmpty();
    assertThat(embedBodies).hasSize(3);
  }
}
