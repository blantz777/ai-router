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

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.google.common.util.concurrent.Futures;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.invocation.InvocationParameters;
import dev.langchain4j.model.embedding.onnx.allminilml6v2.AllMiniLmL6V2EmbeddingModel;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.rag.content.Content;
import dev.langchain4j.rag.query.Query;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.tracing.test.simple.SimpleSpan;
import io.micrometer.tracing.test.simple.SimpleTracer;
import io.qdrant.client.QdrantClient;
import io.qdrant.client.ValueFactory;
import io.qdrant.client.grpc.JsonWithInt.Value;
import io.qdrant.client.grpc.Points.ScoredPoint;
import io.qdrant.client.grpc.Points.SearchPoints;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import net.blantz.airouter.classifier.FollowUp;
import net.blantz.airouter.feedback.RequestTrace;
import net.blantz.airouter.metrics.Spans;
import net.blantz.rag.RagContract;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

@DisplayName("QdrantDirectRetriever")
class QdrantDirectRetrieverTest {

  private static final String COLLECTION = "docs_test";

  private final QdrantClient client = mock(QdrantClient.class);
  private final AllMiniLmL6V2EmbeddingModel embedding = mock(AllMiniLmL6V2EmbeddingModel.class);
  private final TeiScoringModel reranker = mock(TeiScoringModel.class);
  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final SimpleTracer tracer = new SimpleTracer();
  private LogCapture logs;

  @BeforeEach
  @SuppressWarnings({"unchecked", "rawtypes"})
  void setUp() {
    when(embedding.embed(anyString()))
        .thenReturn((Response) Response.from(Embedding.from(new float[] {0.1f, 0.2f})));
    Metrics.addRegistry(registry);
    Spans.use(tracer);
    logs = new LogCapture(QdrantDirectRetriever.class);
  }

  @AfterEach
  void tearDown() {
    sane();
    logs.close();
    Spans.use(null);
    Metrics.removeRegistry(registry);
  }

  // ── fixtures ──────────────────────────────────────────────────────────────

  private QdrantDirectRetriever retriever(
      final TeiScoringModel model,
      final int maxSurvivors,
      final double gate,
      final Function<Object, Set<String>> sourcesFor) {
    return new QdrantDirectRetriever(
        client, embedding, COLLECTION, 5, 0.3f, model, 0.5, maxSurvivors, gate, sourcesFor);
  }

  private QdrantDirectRetriever plain(final double gate) {
    return retriever(null, 0, gate, id -> Set.of());
  }

  private static ScoredPoint point(final float score, final String text) {
    final Map<String, Value> payload = new HashMap<>();
    payload.put(RagContract.TEXT_SEGMENT, ValueFactory.value(text));
    payload.put(RagContract.PATH, ValueFactory.value("p/" + text + ".md"));
    return ScoredPoint.newBuilder().setScore(score).putAllPayload(payload).build();
  }

  private void hits(final List<ScoredPoint> first) {
    when(client.searchAsync(any(SearchPoints.class))).thenReturn(Futures.immediateFuture(first));
  }

  private void hits(final List<ScoredPoint> first, final List<ScoredPoint> second) {
    when(client.searchAsync(any(SearchPoints.class)))
        .thenReturn(Futures.immediateFuture(first), Futures.immediateFuture(second));
  }

  private static Query query(
      final String text, final InvocationParameters params, final Object memoryId) {
    final InvocationContext.Builder ctx = InvocationContext.builder().chatMemoryId(memoryId);
    if (params != null) ctx.invocationParameters(params);
    return Query.from(
        text,
        new dev.langchain4j.rag.query.Metadata.Builder()
            .chatMessage(UserMessage.from(text))
            .chatMemory(List.of())
            .invocationContext(ctx.build())
            .build());
  }

  private static InvocationParameters params(final Object... kv) {
    final InvocationParameters p = new InvocationParameters();
    for (int i = 0; i < kv.length; i += 2) p.put((String) kv[i], kv[i + 1]);
    return p;
  }

  private static List<String> texts(final List<Content> contents) {
    return contents.stream().map(c -> c.textSegment().text()).toList();
  }

  private static Content content(final String text) {
    return Content.from(TextSegment.from(text));
  }

  private static Content content(final String text, final String tag) {
    return Content.from(TextSegment.from(text, Metadata.from("tag", tag)));
  }

  private SimpleSpan span(final String name) {
    return tracer.getSpans().stream()
        .filter(s -> name.equals(s.getName()))
        .findFirst()
        .orElseThrow();
  }

  private long retrievals() {
    final var t =
        registry.find("router.rag.retrieval.duration").tags("collection", COLLECTION).timer();
    return t == null ? 0 : t.count();
  }

  /** Both timers recorded durations, not sums of two clock readings. */
  private void sane() {
    registry
        .getMeters()
        .forEach(
            m -> {
              if (m instanceof io.micrometer.core.instrument.Timer t) {
                assertThat(t.totalTime(java.util.concurrent.TimeUnit.SECONDS)).isLessThan(30);
              }
            });
  }

  private long reranks() {
    final var t =
        registry.find("router.rag.rerank.duration").tags("collection", COLLECTION).timer();
    return t == null ? 0 : t.count();
  }

  private boolean logged(final String line) {
    return logs.messages().contains(line);
  }

  // ── query metadata ───────────────────────────────────────────────────────

  @Test
  @DisplayName("search text: the routed text, else the prompt; blank or odd values fall back")
  void searchText() {
    assertThat(QdrantDirectRetriever.searchText(Query.from("plain"))).isEqualTo("plain");
    assertThat(QdrantDirectRetriever.searchText(query("prompt", null, "s"))).isEqualTo("prompt");
    assertThat(
            QdrantDirectRetriever.searchText(
                query("prompt", params(FollowUp.SEARCH_TEXT, "routed"), "s")))
        .isEqualTo("routed");
    assertThat(
            QdrantDirectRetriever.searchText(
                query("prompt", params(FollowUp.SEARCH_TEXT, "  "), "s")))
        .isEqualTo("prompt");
    assertThat(
            QdrantDirectRetriever.searchText(query("prompt", params(FollowUp.SEARCH_TEXT, 7), "s")))
        .isEqualTo("prompt");
    assertThat(QdrantDirectRetriever.searchText(query("prompt", params(), "s")))
        .isEqualTo("prompt");
  }

  @Test
  @DisplayName("search text: a pronoun follow-up is joined to the previous exchange")
  void searchTextFollowUp() {
    final List<ChatMessage> history =
        List.of(
            UserMessage.from("Tell me about the Millennium Falcon"),
            AiMessage.from("It is a Corellian freighter."));
    final String prompt = "Who owned it before Han?";
    final Query q =
        Query.from(
            prompt,
            new dev.langchain4j.rag.query.Metadata.Builder()
                .chatMessage(UserMessage.from(prompt))
                .chatMemory(history)
                .invocationContext(InvocationContext.builder().build())
                .build());
    final String expected = FollowUp.withPreviousExchange(prompt, history);
    assertThat(expected).isNotEqualTo(prompt);
    assertThat(QdrantDirectRetriever.searchText(q)).isEqualTo(expected);
  }

  @Test
  @DisplayName("rewrite, date limit and the skip mark: read when set, absent otherwise")
  void otherParameters() {
    final Instant since = Instant.parse("2026-11-23T00:00:00Z");
    assertThat(QdrantDirectRetriever.rewriteText(Query.from("q"))).isNull();
    assertThat(QdrantDirectRetriever.rewriteText(query("q", null, "s"))).isNull();
    assertThat(QdrantDirectRetriever.rewriteText(query("q", params(), "s"))).isNull();
    assertThat(
            QdrantDirectRetriever.rewriteText(
                query("q", params(FollowUp.SEARCH_REWRITE, " "), "s")))
        .isNull();
    assertThat(
            QdrantDirectRetriever.rewriteText(query("q", params(FollowUp.SEARCH_REWRITE, 3), "s")))
        .isNull();
    assertThat(
            QdrantDirectRetriever.rewriteText(
                query("q", params(FollowUp.SEARCH_REWRITE, "better"), "s")))
        .isEqualTo("better");
    assertThat(QdrantDirectRetriever.publishedSince(query("q", null, "s"))).isNull();
    assertThat(
            QdrantDirectRetriever.publishedSince(
                query("q", params(FollowUp.PUBLISHED_SINCE, since), "s")))
        .isEqualTo(since);
    assertThat(QdrantDirectRetriever.alreadySearched(query("q", null, "s"))).isFalse();
    assertThat(
            QdrantDirectRetriever.alreadySearched(
                query("q", params(FollowUp.NO_RETRIEVAL, Boolean.FALSE), "s")))
        .isFalse();
  }

  @Test
  @DisplayName("withSummary: the summary on its own line first; none or blank: the chunk")
  void withSummary() {
    final TextSegment bare = TextSegment.from("chunk");
    assertThat(QdrantDirectRetriever.withSummary(bare)).isSameAs(bare);
    final TextSegment blank = TextSegment.from("chunk", Metadata.from(RagContract.SUMMARY, " "));
    assertThat(QdrantDirectRetriever.withSummary(blank)).isSameAs(blank);
    final TextSegment summarized =
        TextSegment.from("chunk", Metadata.from(RagContract.SUMMARY, "  The doc.  "));
    final TextSegment out = QdrantDirectRetriever.withSummary(summarized);
    assertThat(out.text()).isEqualTo("The doc.\nchunk");
    assertThat(out.metadata().getString(RagContract.SUMMARY)).isEqualTo("  The doc.  ");
  }

  // ── retrieve ─────────────────────────────────────────────────────────────

  @Test
  @DisplayName("an already searched call is skipped without touching Qdrant")
  void skipped() {
    final List<Content> out =
        plain(0).retrieve(query("q", params(FollowUp.NO_RETRIEVAL, Boolean.TRUE), "s"));
    assertThat(out).isEmpty();
    verifyNoInteractions(client, embedding);
    assertThat(tracer.getSpans()).isEmpty();
    assertThat(logs.messages())
        .containsExactly(
            "Qdrant retrieval: skipped — the RAG route already searched and found nothing");
  }

  @Test
  @DisplayName("searches the collection with its limit and threshold; keeps Qdrant's order")
  void plainSearch() {
    hits(List.of(point(0.9f, "a"), point(0.5f, "b")));
    final String id = "qdr-" + UUID.randomUUID();
    final List<List<Content>> out = new ArrayList<>();
    RequestTrace.during(id, "s", "ollama", "m", () -> out.add(plain(0).retrieve(Query.from("q"))));

    assertThat(texts(out.get(0))).containsExactly("a", "b");
    final ArgumentCaptor<SearchPoints> req = ArgumentCaptor.forClass(SearchPoints.class);
    verify(client).searchAsync(req.capture());
    assertThat(req.getValue().getCollectionName()).isEqualTo(COLLECTION);
    assertThat(req.getValue().getLimit()).isEqualTo(5);
    assertThat(req.getValue().getScoreThreshold()).isEqualTo(0.3f);
    assertThat(req.getValue().hasFilter()).isFalse();
    assertThat(RequestTrace.find(id).orElseThrow().retrievedChunks()).isEqualTo(2);
    assertThat(retrievals()).isEqualTo(1);
    assertThat(reranks()).isZero();
    final SimpleSpan span = span("rag.retrieval");
    assertThat(span.getTags())
        .containsEntry("collection", COLLECTION)
        .containsEntry("hits", "2")
        .containsEntry("kept", "2");
    assertThat(span.getError()).isNull();
    assertThat(logs.messages())
        .containsExactly(
            "Qdrant retrieval: querying '" + COLLECTION + "' minScore=0.3 maxResults=5",
            "Qdrant retrieval: got 2 results — scores: [0.9000, 0.5000]");
  }

  @Test
  @DisplayName("a session's sources and a date limit narrow the search, and are logged")
  void sourcesAndSince() {
    hits(List.of(point(0.2f, "a")));
    final Instant since = Instant.parse("2026-11-23T00:00:00Z");
    final List<Object> asked = new ArrayList<>();
    final QdrantDirectRetriever r =
        retriever(
            null,
            0,
            0.5,
            id -> {
              asked.add(id);
              return Set.of("wiki");
            });

    // The gate is not applied to sources the client named on purpose.
    final List<Content> out = r.retrieve(query("q", params(FollowUp.PUBLISHED_SINCE, since), "m1"));

    assertThat(texts(out)).containsExactly("a");
    assertThat(asked).containsExactly("m1");
    final ArgumentCaptor<SearchPoints> req = ArgumentCaptor.forClass(SearchPoints.class);
    verify(client).searchAsync(req.capture());
    assertThat(req.getValue().getFilter().getMustCount()).isEqualTo(2);
    assertThat(logs.messages().get(0))
        .isEqualTo(
            "Qdrant retrieval: querying '"
                + COLLECTION
                + "' minScore=0.3 maxResults=5 sources=[wiki] publishedSince="
                + since);
  }

  @Test
  @DisplayName("the gate: below it nothing; at it, or with no gate, everything")
  void gate() {
    hits(List.of(point(0.4f, "a")));
    final String id = "qdr-" + UUID.randomUUID();
    final List<List<Content>> out = new ArrayList<>();
    RequestTrace.during(
        id, "s", "ollama", "m", () -> out.add(plain(0.45).retrieve(query("q", null, "s"))));
    assertThat(out.get(0)).isEmpty();
    assertThat(RequestTrace.find(id).orElseThrow().retrievedChunks()).isZero();
    assertThat(retrievals()).isZero();
    assertThat(logs.messages())
        .contains("Qdrant retrieval: best score 0.4000 below the gate 0.45 — nothing retrieved");

    hits(List.of(point(0.5f, "a")));
    assertThat(texts(plain(0.5).retrieve(query("q", null, "s")))).containsExactly("a");
  }

  @Test
  @DisplayName("the gate with no hits says none; no gate keeps even a negative score")
  void gateNoneAndOff() {
    hits(List.of());
    assertThat(plain(0.45).retrieve(Query.from("q"))).isEmpty();
    assertThat(logged("Qdrant retrieval: best score none below the gate 0.45 — nothing retrieved"))
        .isTrue();

    hits(List.of(point(-0.1f, "neg")));
    assertThat(texts(plain(0).retrieve(Query.from("q")))).containsExactly("neg");
  }

  @Test
  @DisplayName("the rewrite lane's best score can pass the gate; its hits follow the first lane's")
  void rewriteLane() {
    hits(
        List.of(point(0.4f, "a"), point(0.35f, "shared")),
        List.of(point(0.7f, "shared"), point(0.6f, "c")));
    final String id = "qdr-" + UUID.randomUUID();
    final List<List<Content>> out = new ArrayList<>();
    RequestTrace.during(
        id,
        "s",
        "ollama",
        "m",
        () ->
            out.add(
                plain(0.5).retrieve(query("q", params(FollowUp.SEARCH_REWRITE, "better q"), "s"))));

    assertThat(texts(out.get(0))).containsExactly("a", "shared", "c");
    verify(client, times(2)).searchAsync(any(SearchPoints.class));
    verify(embedding).embed("q");
    verify(embedding).embed("better q");
    assertThat(span("rag.retrieval").getTags())
        .containsEntry("hits", "4")
        .containsEntry("kept", "3");
    assertThat(RequestTrace.find(id).orElseThrow().retrievedChunks()).isEqualTo(3);
    assertThat(
            logged(
                "Qdrant retrieval: the rewrite 'better q' got 2 results — scores: [0.7000, 0.6000]"))
        .isTrue();
  }

  @Test
  @DisplayName("a rewrite equal to the search text, or one that finds nothing, is one lane")
  void rewriteSameOrEmpty() {
    hits(List.of(point(0.9f, "a")));
    assertThat(texts(plain(0).retrieve(query("q", params(FollowUp.SEARCH_REWRITE, "q"), "s"))))
        .containsExactly("a");
    verify(client, times(1)).searchAsync(any(SearchPoints.class));

    hits(List.of(point(0.9f, "a"), point(0.8f, "b")), List.of());
    when(reranker.scoreAll(anyList(), eq("q"))).thenReturn(List.of(0.2, 0.9));
    final List<Content> out =
        retriever(reranker, 0, 0, id -> Set.of())
            .retrieve(query("q", params(FollowUp.SEARCH_REWRITE, "other"), "s"));
    assertThat(texts(out)).containsExactly("b");
    verify(reranker, never()).scoreAll(anyList(), eq("other"));
    assertThat(logs.messages()).noneMatch(m -> m.contains("the rewrite"));
  }

  @Test
  @DisplayName("a failed search is no context; the span records the error")
  void failure() {
    when(client.searchAsync(any(SearchPoints.class)))
        .thenReturn(Futures.immediateFailedFuture(new IllegalStateException("down")));
    assertThat(plain(0).retrieve(Query.from("q"))).isEmpty();
    assertThat(span("rag.retrieval").getError()).isNotNull();
    assertThat(retrievals()).isZero();
    assertThat(logs.messages())
        .contains(
            "Qdrant retrieval failed for collection '"
                + COLLECTION
                + "' — proceeding without context");
  }

  // ── applyReranking ───────────────────────────────────────────────────────

  @Test
  @DisplayName("rerank: without a model, or nothing to rank, the list as it is")
  void rerankNothing() {
    final List<Content> in = List.of(content("a"));
    assertThat(plain(0).applyReranking(in, "q")).isSameAs(in);
    final List<Content> none = List.of();
    assertThat(retriever(reranker, 0, 0, id -> Set.of()).applyReranking(none, "q")).isSameAs(none);
    verifyNoInteractions(reranker);
  }

  @Test
  @DisplayName("rerank: scores the summary with the chunk, keeps those at the bar, best first")
  @SuppressWarnings("unchecked")
  void rerankKeeps() {
    final List<Content> in =
        List.of(
            Content.from(TextSegment.from("a", Metadata.from(RagContract.SUMMARY, "About a."))),
            content("b"),
            content("c"),
            content("d"));
    when(reranker.scoreAll(anyList(), eq("q"))).thenReturn(List.of(0.5, 0.49, 0.9, 0.7));

    final List<Content> out = retriever(reranker, 0, 0, id -> Set.of()).applyReranking(in, "q");

    assertThat(texts(out)).containsExactly("c", "d", "a");
    final ArgumentCaptor<List<TextSegment>> segs = ArgumentCaptor.forClass(List.class);
    verify(reranker).scoreAll(segs.capture(), eq("q"));
    assertThat(segs.getValue().get(0).text()).isEqualTo("About a.\na");
    assertThat(segs.getValue().get(1).text()).isEqualTo("b");
    assertThat(reranks()).isEqualTo(1);
    assertThat(span("rag.rerank").getTags())
        .containsEntry("collection", COLLECTION)
        .containsEntry("candidates", "4");
    assertThat(logged("Reranker: 3/4 chunks survived minScore=0.5 (cap=none)")).isTrue();
  }

  @Test
  @DisplayName("rerank: capped at the survivors limit")
  void rerankCapped() {
    final List<Content> in = List.of(content("a"), content("b"), content("c"));
    when(reranker.scoreAll(anyList(), eq("q"))).thenReturn(List.of(0.6, 0.8, 0.7));
    final QdrantDirectRetriever r = retriever(reranker, 2, 0, id -> Set.of());
    assertThat(texts(r.applyReranking(in, "q"))).containsExactly("b", "c");
    assertThat(logged("Reranker: 2/3 chunks survived minScore=0.5 (cap=2)")).isTrue();

    // Exactly at the cap: all kept.
    when(reranker.scoreAll(anyList(), eq("q2"))).thenReturn(List.of(0.6, 0.8));
    assertThat(texts(r.applyReranking(List.of(content("a"), content("b")), "q2")))
        .containsExactly("b", "a");
  }

  @Test
  @DisplayName("rerank unavailable: Qdrant's top survivors-limit, or all without a limit")
  void rerankUnavailable() {
    when(reranker.scoreAll(anyList(), anyString()))
        .thenThrow(new TeiScoringModel.Unavailable("down", null));
    final List<Content> in = List.of(content("a"), content("b"), content("c"));

    assertThat(texts(retriever(reranker, 2, 0, id -> Set.of()).applyReranking(in, "q")))
        .containsExactly("a", "b");
    assertThat(logged("Reranker: unavailable, keeping Qdrant's top 2 of 3")).isTrue();
    assertThat(texts(retriever(reranker, 5, 0, id -> Set.of()).applyReranking(in, "q")))
        .containsExactly("a", "b", "c");
    assertThat(texts(retriever(reranker, 0, 0, id -> Set.of()).applyReranking(in, "q")))
        .containsExactly("a", "b", "c");
    assertThat(logged("Reranker: unavailable, keeping Qdrant's top 3 of 3")).isTrue();
    assertThat(reranks()).isEqualTo(3);
    assertThat(span("rag.rerank").getError()).isInstanceOf(TeiScoringModel.Unavailable.class);
  }

  // ── bothLanes ────────────────────────────────────────────────────────────

  @Test
  @DisplayName("both lanes without a model: the first lane's chunks, then the second's new ones")
  void bothLanesUnion() {
    final List<Content> out =
        plain(0)
            .bothLanes(
                List.of(content("a"), content("b")), "q", List.of(content("b"), content("c")), "r");
    assertThat(texts(out)).containsExactly("a", "b", "c");
  }

  @Test
  @DisplayName("both lanes: each scored on its own query; a shared chunk keeps its better score")
  void bothLanesScored() {
    when(reranker.scoreAll(anyList(), eq("q"))).thenReturn(List.of(0.6, 0.55, 0.3));
    when(reranker.scoreAll(anyList(), eq("r"))).thenReturn(List.of(0.9, 0.7));
    final List<Content> out =
        retriever(reranker, 0, 0, id -> Set.of())
            .bothLanes(
                List.of(content("a"), content("b"), content("low")),
                "q",
                List.of(content("b"), content("c")),
                "r");
    assertThat(texts(out)).containsExactly("b", "c", "a");
    assertThat(reranks()).isEqualTo(2);
    assertThat(logged("Reranker: 3/4 chunks of both lanes survived minScore=0.5 (cap=none)"))
        .isTrue();
  }

  @Test
  @DisplayName("both lanes: a tie keeps the first lane's chunk; capped at the survivors limit")
  void bothLanesTieAndCap() {
    when(reranker.scoreAll(anyList(), eq("q"))).thenReturn(List.of(0.8, 0.6, 0.7));
    when(reranker.scoreAll(anyList(), eq("r"))).thenReturn(List.of(0.8));
    final List<Content> out =
        retriever(reranker, 2, 0, id -> Set.of())
            .bothLanes(
                List.of(content("a", "first"), content("b"), content("c")),
                "q",
                List.of(content("a", "second")),
                "r");
    assertThat(texts(out)).containsExactly("a", "c");
    assertThat(out.get(0).textSegment().metadata().getString("tag")).isEqualTo("first");
    assertThat(logged("Reranker: 2/3 chunks of both lanes survived minScore=0.5 (cap=2)")).isTrue();

    // Exactly at the cap: all kept.
    when(reranker.scoreAll(anyList(), eq("q2"))).thenReturn(List.of(0.6));
    when(reranker.scoreAll(anyList(), eq("r2"))).thenReturn(List.of(0.9));
    assertThat(
            texts(
                retriever(reranker, 2, 0, id -> Set.of())
                    .bothLanes(List.of(content("x")), "q2", List.of(content("y")), "r2")))
        .containsExactly("y", "x");
  }

  @Test
  @DisplayName("both lanes: an empty lane isn't sent to the reranker")
  void bothLanesEmptyLane() {
    when(reranker.scoreAll(anyList(), eq("q"))).thenReturn(List.of(0.9));
    final List<Content> out =
        retriever(reranker, 0, 0, id -> Set.of())
            .bothLanes(List.of(content("a")), "q", List.of(), "r");
    assertThat(texts(out)).containsExactly("a");
    verify(reranker, never()).scoreAll(anyList(), eq("r"));
    assertThat(reranks()).isEqualTo(1);
  }

  @Test
  @DisplayName("both lanes, reranker unavailable: Qdrant's top survivors-limit of both")
  void bothLanesUnavailable() {
    when(reranker.scoreAll(anyList(), anyString()))
        .thenThrow(new TeiScoringModel.Unavailable("down", null));
    final List<Content> first = List.of(content("a"), content("b"));
    final List<Content> second = List.of(content("c"), content("d"));

    assertThat(texts(retriever(reranker, 3, 0, id -> Set.of()).bothLanes(first, "q", second, "r")))
        .containsExactly("a", "b", "c");
    assertThat(logged("Reranker: unavailable, keeping Qdrant's top 3 of both lanes")).isTrue();
    assertThat(texts(retriever(reranker, 0, 0, id -> Set.of()).bothLanes(first, "q", second, "r")))
        .containsExactly("a", "b", "c", "d");
    assertThat(logged("Reranker: unavailable, keeping Qdrant's top 4 of both lanes")).isTrue();
    assertThat(reranks()).isEqualTo(2);
    assertThat(span("rag.rerank").getError()).isInstanceOf(TeiScoringModel.Unavailable.class);
  }

  @Test
  @DisplayName("the eight-argument constructor has no gate and no source scope")
  void shortConstructor() {
    hits(List.of(point(0.1f, "a")));
    final QdrantDirectRetriever r =
        new QdrantDirectRetriever(client, embedding, COLLECTION, 3, 0.2f, null, 0.5, 0);
    assertThat(texts(r.retrieve(query("q", null, "s")))).containsExactly("a");
    final ArgumentCaptor<SearchPoints> req = ArgumentCaptor.forClass(SearchPoints.class);
    verify(client).searchAsync(req.capture());
    assertThat(req.getValue().getLimit()).isEqualTo(3);
    assertThat(req.getValue().hasFilter()).isFalse();
  }

  @Test
  @DisplayName("search text: a prompt that doesn't refer back stays alone, even after a question")
  void searchTextNewQuestion() {
    final List<ChatMessage> history =
        List.of(UserMessage.from("Tell me about the Millennium Falcon"), AiMessage.from("A ship."));
    final String prompt = "What does IDIC stand for in Star Trek?";
    final Query q =
        Query.from(
            prompt,
            new dev.langchain4j.rag.query.Metadata.Builder()
                .chatMessage(UserMessage.from(prompt))
                .chatMemory(history)
                .invocationContext(InvocationContext.builder().build())
                .build());
    assertThat(QdrantDirectRetriever.searchText(q)).isEqualTo(prompt);
  }

  @Test
  @DisplayName("no gate keeps hits whose scores are all negative")
  void noGateNegative() {
    hits(List.of(point(-0.2f, "a")), List.of(point(-0.1f, "b")));
    assertThat(texts(plain(0).retrieve(query("q", params(FollowUp.SEARCH_REWRITE, "r"), "s"))))
        .containsExactly("a", "b");
  }

  @Test
  @DisplayName("the gate's log names the rewrite lane's best when only it found anything")
  void gateRewriteOnly() {
    hits(List.of(), List.of(point(0.3f, "b")));
    assertThat(plain(0.45).retrieve(query("q", params(FollowUp.SEARCH_REWRITE, "r"), "s")))
        .isEmpty();
    assertThat(
            logged("Qdrant retrieval: best score 0.3000 below the gate 0.45 — nothing retrieved"))
        .isTrue();
  }

  @Test
  @DisplayName("one lane with a reranker is reranked as one lane")
  void oneLaneReranked() {
    hits(List.of(point(0.9f, "a"), point(0.8f, "b")));
    when(reranker.scoreAll(anyList(), eq("q"))).thenReturn(List.of(0.2, 0.9));
    assertThat(texts(retriever(reranker, 0, 0, id -> Set.of()).retrieve(query("q", null, "s"))))
        .containsExactly("b");
    assertThat(logged("Reranker: 1/2 chunks survived minScore=0.5 (cap=none)")).isTrue();
  }

  @Test
  @DisplayName("fewer survivors than the cap are all kept; a lane score at the bar survives")
  void underCap() {
    when(reranker.scoreAll(anyList(), eq("q"))).thenReturn(List.of(0.9));
    assertThat(
            texts(
                retriever(reranker, 5, 0, id -> Set.of())
                    .applyReranking(List.of(content("a")), "q")))
        .containsExactly("a");
    when(reranker.scoreAll(anyList(), eq("q2"))).thenReturn(List.of(0.5));
    when(reranker.scoreAll(anyList(), eq("r2"))).thenReturn(List.of(0.4));
    assertThat(
            texts(
                retriever(reranker, 5, 0, id -> Set.of())
                    .bothLanes(List.of(content("x")), "q2", List.of(content("y")), "r2")))
        .containsExactly("x");
  }
}
