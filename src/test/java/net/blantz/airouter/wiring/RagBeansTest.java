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
package net.blantz.airouter.wiring;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.node.TextNode;
import com.google.common.util.concurrent.Futures;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.embedding.onnx.allminilml6v2.AllMiniLmL6V2EmbeddingModel;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.rag.content.Content;
import dev.langchain4j.rag.content.retriever.ContentRetriever;
import dev.langchain4j.rag.query.Query;
import io.qdrant.client.QdrantClient;
import io.qdrant.client.grpc.JsonWithInt.Struct;
import io.qdrant.client.grpc.JsonWithInt.Value;
import io.qdrant.client.grpc.Points.ScoredPoint;
import io.qdrant.client.grpc.Points.SearchPoints;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.blantz.airouter.config.LogCapture;
import net.blantz.airouter.config.QdrantConfig;
import net.blantz.airouter.config.RerankerConfig;
import net.blantz.airouter.config.RetrieverConfig;
import net.blantz.airouter.rag.QdrantDirectRetriever;
import net.blantz.airouter.rag.RagScope;
import net.blantz.airouter.rag.RagSources;
import net.blantz.airouter.rag.TeiScoringModel;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

@ExtendWith(MockitoExtension.class)
@DisplayName("RagBeans")
class RagBeansTest {

  private RagBeans rag;

  private static QdrantConfig qdrantConfig() {
    QdrantConfig qdrantConfig = new QdrantConfig();
    qdrantConfig.setHost("localhost");
    qdrantConfig.setPort(6334);
    qdrantConfig.setCollection("documents");
    return qdrantConfig;
  }

  @BeforeEach
  void setUp() {
    rag = new RagBeans(qdrantConfig(), new RerankerConfig(), new RetrieverConfig(), null);
  }

  /** What the client built for this API key sends with each call, or null when nothing. */
  private static Object credentialsSentWith(final String apiKey) {
    QdrantConfig qc = qdrantConfig();
    qc.setApiKey(apiKey);
    // The gRPC client is built lazily (no connection until a call is made), so this is safe.
    try (QdrantClient client =
        new RagBeans(qc, new RerankerConfig(), new RetrieverConfig(), null).qdrantClient()) {
      return client.grpcClient().points().getCallOptions().getCredentials();
    }
  }

  @Test
  @DisplayName("qdrantClient sends the API key when one is configured")
  void qdrantClientWithApiKey() {
    assertNotNull(credentialsSentWith("secret-key"));
  }

  @ParameterizedTest(name = "API key [{0}]")
  @NullSource
  @ValueSource(strings = {"", " "})
  @DisplayName("qdrantClient sends no API key when none is configured")
  void qdrantClientWithoutApiKey(final String noKey) {
    assertNull(credentialsSentWith(noKey));
  }

  @Test
  @DisplayName("the embedding model is warmed up and its load time logged")
  void theEmbeddingModelIsWarmedUpAndItsLoadTimeLogged() {
    try (LogCapture log = new LogCapture(RagBeans.class)) {
      AllMiniLmL6V2EmbeddingModel model = rag.embeddingModel();

      assertEquals(384, model.embed("hello").content().vector().length);
      Matcher ms =
          log.lines().stream()
              .map(Pattern.compile("dim=384 in (\\d+)ms")::matcher)
              .filter(Matcher::find)
              .findFirst()
              .orElseThrow();
      // The time it took, not the time of day: loading never takes ten minutes.
      assertTrue(Long.parseLong(ms.group(1)) < 600_000, ms.group());
    }
  }

  // ── scoringModel ──────────────────────────────────────────────────────────

  @Nested
  @DisplayName("scoringModel")
  class BuildScoringModelTests {

    private TeiScoringModel scoring(RerankerConfig rc) {
      return new RagBeans(qdrantConfig(), rc, new RetrieverConfig(), null).scoringModel();
    }

    private RerankerConfig rerankerCfg(boolean enabled, String baseUrl) {
      RerankerConfig rc = new RerankerConfig();
      rc.setEnabled(enabled);
      rc.setBaseUrl(baseUrl != null ? baseUrl : "");
      return rc;
    }

    @Test
    @DisplayName("returns null when reranker is disabled, even with a URL")
    void disabledReturnsNull() throws Exception {
      assertNull(scoring(rerankerCfg(false, "")));
      assertNull(scoring(rerankerCfg(false, "http://h:8090")));
    }

    @Test
    @DisplayName("returns null when reranker is enabled but base URL is null")
    void enabledNullUrlReturnsNull() throws Exception {
      assertNull(scoring(rerankerCfg(true, null)));
    }

    @Test
    @DisplayName("returns null when reranker is enabled but base URL field is literally null")
    void enabledLiterallyNullUrlReturnsNull() throws Exception {
      RerankerConfig rc = new RerankerConfig();
      rc.setEnabled(true);
      rc.setBaseUrl(null);
      assertNull(scoring(rc));
    }

    @Test
    @DisplayName("returns null when reranker is enabled but base URL is blank")
    void enabledBlankUrlReturnsNull() throws Exception {
      assertNull(scoring(rerankerCfg(true, "   ")));
    }

    @Test
    @DisplayName("returns a TeiScoringModel when reranker is enabled with a valid URL")
    void enabledWithValidUrlReturnsScoringModel() throws Exception {
      assertNotNull(scoring(rerankerCfg(true, "http://10.0.1.252:8090")));
    }

    @Test
    @DisplayName("is built once and shared by every retriever (Ai-router#25)")
    void builtOnce() {
      RagBeans rag =
          new RagBeans(
              qdrantConfig(), rerankerCfg(true, "http://h:8090"), new RetrieverConfig(), null);
      assertSame(rag.scoringModel(), rag.scoringModel());
    }
  }

  // ── QdrantDirectRetriever ─────────────────────────────────────────────────

  @Nested
  @DisplayName("QdrantDirectRetriever")
  @ExtendWith(MockitoExtension.class)
  class QdrantDirectRetrieverTests {

    @Mock private QdrantClient qdrantClient;
    @Mock private AllMiniLmL6V2EmbeddingModel embeddingModel;

    @SuppressWarnings("unchecked")
    private ContentRetriever newRetriever(int maxResults, float minScore) throws Exception {
      return newRetriever(maxResults, minScore, null, 0.5, 0);
    }

    @SuppressWarnings("unchecked")
    private ContentRetriever newRetriever(
        int maxResults, float minScore, TeiScoringModel scoringModel, double rerankerMinScore)
        throws Exception {
      return newRetriever(maxResults, minScore, scoringModel, rerankerMinScore, 0);
    }

    private ContentRetriever newRetriever(
        int maxResults,
        float minScore,
        TeiScoringModel scoringModel,
        double rerankerMinScore,
        int maxSurvivors) {
      return new QdrantDirectRetriever(
          qdrantClient,
          embeddingModel,
          "documents",
          maxResults,
          minScore,
          scoringModel,
          rerankerMinScore,
          maxSurvivors);
    }

    @SuppressWarnings("unchecked")
    private void stubEmbedding() {
      Embedding emb = Embedding.from(new float[] {0.1f, 0.2f, 0.3f});
      Response<Embedding> resp = Response.from(emb);
      when(embeddingModel.embed(anyString())).thenReturn((Response) resp);
    }

    private ScoredPoint textPoint(String text, float score) {
      return ScoredPoint.newBuilder()
          .setScore(score)
          .putPayload("text_segment", Value.newBuilder().setStringValue(text).build())
          .putPayload("source", Value.newBuilder().setStringValue("file.md").build())
          .build();
    }

    @SuppressWarnings("unchecked")
    private void stubSearch(List<ScoredPoint> points) {
      when(qdrantClient.searchAsync(any(SearchPoints.class)))
          .thenReturn(Futures.immediateFuture(points));
    }

    private Query queryWith(String text, String searchText, List<ChatMessage> memory) {
      dev.langchain4j.invocation.InvocationParameters params =
          new dev.langchain4j.invocation.InvocationParameters();
      if (searchText != null) params.put("searchText", searchText);
      dev.langchain4j.invocation.InvocationContext ctx =
          dev.langchain4j.invocation.InvocationContext.builder()
              .invocationParameters(params)
              .build();
      return Query.from(
          text,
          new dev.langchain4j.rag.query.Metadata.Builder()
              .chatMessage(UserMessage.from(text))
              .chatMemory(memory)
              .invocationContext(ctx)
              .build());
    }

    @Test
    @DisplayName(
        "ragRetriever tells RagAgent when no chunk matched, and passes real chunks through")
    void ragRetrieverNoMatchNotice() throws Exception {
      stubEmbedding();
      when(qdrantClient.searchAsync(any(SearchPoints.class)))
          .thenReturn(Futures.immediateFuture(List.of()))
          .thenReturn(Futures.immediateFuture(List.of(textPoint("Borg Queen", 0.9f))));
      ContentRetriever retriever = RagBeansTest.this.rag.ragRetriever(qdrantClient, embeddingModel);

      List<Content> none = retriever.retrieve(Query.from("the Borg Queen"));
      List<Content> some = retriever.retrieve(Query.from("the Borg Queen"));

      assertAll(
          () -> assertEquals(1, none.size()),
          () -> assertEquals(RagSources.NO_MATCHING_DOCUMENTS, none.get(0).textSegment().text()),
          () -> assertEquals("Borg Queen", some.get(0).textSegment().text()));
    }

    @SuppressWarnings("unchecked")
    private org.springframework.beans.factory.ObjectProvider<
            net.blantz.airouter.code.CodeContextRetriever>
        codeProvider(final net.blantz.airouter.code.CodeContextRetriever code) {
      final org.springframework.beans.factory.ObjectProvider<
              net.blantz.airouter.code.CodeContextRetriever>
          provider = mock(org.springframework.beans.factory.ObjectProvider.class);
      when(provider.getIfAvailable()).thenReturn(code);
      return provider;
    }

    @Test
    @DisplayName(
        "plannerRetriever: documents, then matching code; documents only without code search")
    void plannerRetrieverAddsCode() throws Exception {
      stubEmbedding();
      when(qdrantClient.searchAsync(any(SearchPoints.class)))
          .thenReturn(Futures.immediateFuture(List.of(textPoint("Doc", 0.9f))));
      final net.blantz.airouter.code.CodeContextRetriever code =
          mock(net.blantz.airouter.code.CodeContextRetriever.class);
      when(code.retrieve(any())).thenReturn(List.of(Content.from("Code")));

      final List<Content> both =
          rag.plannerRetriever(qdrantClient, embeddingModel, codeProvider(code))
              .retrieve(Query.from("plan it"));
      final List<Content> docsOnly =
          rag.plannerRetriever(qdrantClient, embeddingModel, codeProvider(null))
              .retrieve(Query.from("plan it"));

      assertAll(
          () ->
              assertEquals(
                  List.of("Doc", "Code"), both.stream().map(c -> c.textSegment().text()).toList()),
          () -> assertEquals(1, docsOnly.size()));
    }

    @Test
    @DisplayName("coderRetriever: the code retriever, or nothing without code search")
    void coderRetriever() {
      final net.blantz.airouter.code.CodeContextRetriever code =
          mock(net.blantz.airouter.code.CodeContextRetriever.class);
      when(code.retrieve(any())).thenReturn(List.of(Content.from("Code")));
      assertEquals(
          "Code",
          rag.coderRetriever(codeProvider(code))
              .retrieve(Query.from("x"))
              .get(0)
              .textSegment()
              .text());
      assertTrue(rag.coderRetriever(codeProvider(null)).retrieve(Query.from("x")).isEmpty());
    }

    private ContentRetriever gated(
        TeiScoringModel scorer, java.util.function.Function<Object, java.util.Set<String>> scope) {
      return new QdrantDirectRetriever(
          qdrantClient, embeddingModel, "documents", 5, 0.4f, scorer, 0.5, 0, 0.5, scope);
    }

    private Query inSession(String text) {
      return Query.from(
          text,
          new dev.langchain4j.rag.query.Metadata.Builder()
              .chatMessage(UserMessage.from(text))
              .invocationContext(
                  dev.langchain4j.invocation.InvocationContext.builder().chatMemoryId("s").build())
              .build());
    }

    @Test
    @DisplayName("probe gate: below the gate nothing is retrieved and the reranker isn't asked")
    void gateBelow() throws Exception {
      stubEmbedding();
      TeiScoringModel scorer = mock(TeiScoringModel.class);
      stubSearch(List.of(textPoint("weak", 0.45f)));
      assertTrue(gated(scorer, id -> java.util.Set.of()).retrieve(Query.from("x")).isEmpty());
      stubSearch(List.of());
      assertTrue(gated(scorer, id -> java.util.Set.of()).retrieve(Query.from("x")).isEmpty());
      verifyNoInteractions(scorer);
    }

    @Test
    @DisplayName("probe gate: at or above the gate the chunks go on as before")
    void gateAbove() throws Exception {
      stubEmbedding();
      stubSearch(List.of(textPoint("strong", 0.55f), textPoint("weak", 0.45f)));
      assertEquals(2, gated(null, id -> java.util.Set.of()).retrieve(Query.from("x")).size());
    }

    @Test
    @DisplayName("the retriever beans search within the sources the session's RAG scope names")
    void theRagScopesSourcesFilterTheBeansSearch() {
      stubEmbedding();
      stubSearch(List.of());
      RagScope scope = new RagScope();
      scope.set("s", TextNode.valueOf("baeldung"));
      StaticListableBeanFactory beans = new StaticListableBeanFactory();
      beans.addBean("ragScope", scope);

      new RagBeans(
              qdrantConfig(),
              new RerankerConfig(),
              new RetrieverConfig(),
              beans.getBeanProvider(RagScope.class))
          .ragRetriever(qdrantClient, embeddingModel)
          .retrieve(inSession("x"));

      ArgumentCaptor<SearchPoints> req = ArgumentCaptor.forClass(SearchPoints.class);
      verify(qdrantClient).searchAsync(req.capture());
      assertEquals(
          List.of("baeldung"),
          req.getValue()
              .getFilter()
              .getMust(0)
              .getField()
              .getMatch()
              .getKeywords()
              .getStringsList());
    }

    @Test
    @DisplayName("generalRetriever is built over the same search, and finds nothing in nothing")
    void theGeneralRetrieverIsBuilt() {
      stubEmbedding();
      stubSearch(List.of());

      assertTrue(
          RagBeansTest.this
              .rag
              .generalRetriever(qdrantClient, embeddingModel)
              .retrieve(Query.from("x"))
              .isEmpty());
    }

    @Test
    @DisplayName("sources a session names filter the search and lift the gate")
    void sourcesScope() throws Exception {
      stubEmbedding();
      stubSearch(List.of(textPoint("weak", 0.45f)));
      List<Content> found =
          gated(null, id -> "s".equals(id) ? java.util.Set.of("baeldung") : java.util.Set.of())
              .retrieve(inSession("x"));
      assertEquals(1, found.size());
      ArgumentCaptor<SearchPoints> req = ArgumentCaptor.forClass(SearchPoints.class);
      verify(qdrantClient).searchAsync(req.capture());
      assertEquals(
          List.of("baeldung"),
          req.getValue()
              .getFilter()
              .getMust(0)
              .getField()
              .getMatch()
              .getKeywords()
              .getStringsList());
    }

    @Test
    @DisplayName("searches with the router's searchText when one is passed")
    void searchesWithRoutedText() throws Exception {
      stubEmbedding();
      stubSearch(List.of());
      newRetriever(5, 0.3f).retrieve(queryWith("the course", "JPA course\nthe course", List.of()));
      verify(embeddingModel).embed("JPA course\nthe course");
    }

    @Test
    @DisplayName("without searchText, a pronoun follow-up is joined to the previous question")
    void joinsPronounFollowUp() throws Exception {
      stubEmbedding();
      stubSearch(List.of());
      newRetriever(5, 0.3f)
          .retrieve(
              queryWith(
                  "What does its symbol look like?",
                  "  ",
                  List.of(
                      UserMessage.from("What is IDIC?"), AiMessage.from("Infinite Diversity"))));
      verify(embeddingModel)
          .embed("What is IDIC?\nInfinite Diversity\nWhat does its symbol look like?");
    }

    @Test
    @DisplayName("a query without metadata is searched as is")
    void plainQuery() throws Exception {
      stubEmbedding();
      stubSearch(List.of());
      newRetriever(5, 0.3f).retrieve(Query.from("What is IDIC?"));
      verify(embeddingModel).embed("What is IDIC?");
    }

    @Test
    @DisplayName("skips points whose text_segment is a struct rather than a flat string")
    void skipsStructTextSegment() throws Exception {
      stubEmbedding();
      Struct struct =
          Struct.newBuilder()
              .putFields("text", Value.newBuilder().setStringValue("hello world").build())
              .build();
      ScoredPoint structPoint =
          ScoredPoint.newBuilder()
              .setScore(0.9f)
              .putPayload("text_segment", Value.newBuilder().setStructValue(struct).build())
              .build();
      stubSearch(List.of(structPoint, textPoint("kept", 0.8f)));

      List<Content> result = newRetriever(5, 0.65f).retrieve(Query.from("what is hello"));

      assertAll(
          () -> assertEquals(1, result.size()),
          () -> assertEquals("kept", result.get(0).textSegment().text()),
          () ->
              assertEquals("file.md", result.get(0).textSegment().metadata().getString("source")));
    }

    @Test
    @DisplayName("copies payload metadata with its own type and skips null/list/struct values")
    void copiesTypedMetadata() throws Exception {
      stubEmbedding();
      ScoredPoint point =
          ScoredPoint.newBuilder()
              .setScore(0.9f)
              .putPayload("text_segment", Value.newBuilder().setStringValue("chunk").build())
              .putPayload("source", Value.newBuilder().setStringValue("file.md").build())
              .putPayload("chunk_index", Value.newBuilder().setIntegerValue(7).build())
              .putPayload("weight", Value.newBuilder().setDoubleValue(0.5).build())
              .putPayload("draft", Value.newBuilder().setBoolValue(true).build())
              .putPayload(
                  "nothing",
                  Value.newBuilder()
                      .setNullValue(io.qdrant.client.grpc.JsonWithInt.NullValue.NULL_VALUE)
                      .build())
              .putPayload(
                  "tags",
                  Value.newBuilder()
                      .setListValue(
                          io.qdrant.client.grpc.JsonWithInt.ListValue.newBuilder()
                              .addValues(Value.newBuilder().setStringValue("a").build()))
                      .build())
              .putPayload(
                  "nested", Value.newBuilder().setStructValue(Struct.newBuilder().build()).build())
              .build();
      stubSearch(List.of(point));

      List<Content> result = newRetriever(5, 0.65f).retrieve(Query.from("query"));

      dev.langchain4j.data.document.Metadata md = result.get(0).textSegment().metadata();
      assertAll(
          () -> assertEquals("chunk", result.get(0).textSegment().text()),
          () -> assertEquals("file.md", md.getString("source")),
          () -> assertEquals(7L, md.getLong("chunk_index")),
          () -> assertEquals(0.5, md.getDouble("weight")),
          () -> assertEquals("true", md.getString("draft")),
          () -> assertFalse(md.containsKey("nothing")),
          () -> assertFalse(md.containsKey("tags")),
          () -> assertFalse(md.containsKey("nested")),
          () -> assertFalse(md.containsKey("text_segment")));
    }

    @Test
    @DisplayName("maps a plain (non-struct) string text_segment payload")
    void mapsPlainStringResult() throws Exception {
      stubEmbedding();
      ScoredPoint point =
          ScoredPoint.newBuilder()
              .setScore(0.8f)
              .putPayload("text_segment", Value.newBuilder().setStringValue("plain text").build())
              .build();
      stubSearch(List.of(point));

      ContentRetriever retriever = newRetriever(5, 0.65f);
      List<Content> result = retriever.retrieve(Query.from("query"));

      assertAll(
          () -> assertEquals(1, result.size()),
          () -> assertEquals("plain text", result.get(0).textSegment().text()));
    }

    @Test
    @DisplayName("skips points that have no text_segment payload key")
    void skipsPointsWithoutText() throws Exception {
      stubEmbedding();
      ScoredPoint noText =
          ScoredPoint.newBuilder()
              .setScore(0.95f)
              .putPayload("other", Value.newBuilder().setStringValue("x").build())
              .build();
      stubSearch(List.of(noText, textPoint("kept", 0.7f)));

      ContentRetriever retriever = newRetriever(5, 0.65f);
      List<Content> result = retriever.retrieve(Query.from("query"));

      assertAll(
          () -> assertEquals(1, result.size()),
          () -> assertTrue(result.get(0).textSegment().text().contains("kept")));
    }

    @Test
    @DisplayName("returns an empty list when the search yields no points")
    void emptyResults() throws Exception {
      stubEmbedding();
      stubSearch(List.of());

      ContentRetriever retriever = newRetriever(8, 0.65f);
      List<Content> result = retriever.retrieve(Query.from("nothing matches"));

      assertTrue(result.isEmpty());
    }

    @Test
    @DisplayName("returns an empty list and swallows the error when search throws")
    void searchFailureReturnsEmpty() throws Exception {
      stubEmbedding();
      when(qdrantClient.searchAsync(any(SearchPoints.class)))
          .thenThrow(new RuntimeException("qdrant down"));

      ContentRetriever retriever = newRetriever(5, 0.65f);
      List<Content> result = retriever.retrieve(Query.from("query"));

      assertTrue(result.isEmpty());
    }

    @Test
    @DisplayName("returns an empty list when the embedding model itself fails")
    void embeddingFailureReturnsEmpty() throws Exception {
      when(embeddingModel.embed(anyString())).thenThrow(new RuntimeException("onnx error"));

      ContentRetriever retriever = newRetriever(5, 0.65f);
      List<Content> result = retriever.retrieve(Query.from("query"));

      assertTrue(result.isEmpty());
    }

    // ── applyReranking ────────────────────────────────────────────────────────

    @Test
    @DisplayName("applyReranking is a no-op when no scoring model is configured")
    void rerankingSkippedWithNullModel() throws Exception {
      stubEmbedding();
      stubSearch(List.of(textPoint("alpha", 0.9f), textPoint("beta", 0.7f)));

      ContentRetriever retriever = newRetriever(5, 0.65f, null, 0.5);
      List<Content> result = retriever.retrieve(Query.from("query"));

      assertEquals(2, result.size(), "all chunks returned without reranking");
    }

    @Test
    @DisplayName("applyReranking is a no-op when Qdrant returns no results")
    void rerankingSkippedOnEmptyResults() throws Exception {
      stubEmbedding();
      stubSearch(List.of());
      TeiScoringModel neverCalled = mock(TeiScoringModel.class);

      ContentRetriever retriever = newRetriever(5, 0.65f, neverCalled, 0.5);
      List<Content> result = retriever.retrieve(Query.from("query"));

      assertTrue(result.isEmpty());
      verify(neverCalled, never()).scoreAll(any(), any());
    }

    @Test
    @DisplayName("applyReranking keeps chunks that meet or exceed minScore")
    void rerankingKeepsHighScoredChunks() throws Exception {
      stubEmbedding();
      stubSearch(List.of(textPoint("relevant", 0.9f), textPoint("irrelevant", 0.8f)));

      TeiScoringModel scorer = mock(TeiScoringModel.class);
      when(scorer.scoreAll(any(), any())).thenReturn(List.of(0.85, 0.03));

      ContentRetriever retriever = newRetriever(5, 0.65f, scorer, 0.5);
      List<Content> result = retriever.retrieve(Query.from("query"));

      assertAll(
          () -> assertEquals(1, result.size()),
          () -> assertTrue(result.get(0).textSegment().text().contains("relevant")));
    }

    @Test
    @DisplayName("a failed reranker keeps Qdrant's top chunks, not none (Ai-router#12)")
    void rerankerFailureKeepsQdrantOrder() throws Exception {
      stubEmbedding();
      stubSearch(
          List.of(textPoint("alpha", 0.9f), textPoint("beta", 0.8f), textPoint("gamma", 0.7f)));
      TeiScoringModel scorer = mock(TeiScoringModel.class);
      when(scorer.scoreAll(any(), any())).thenThrow(new TeiScoringModel.Unavailable("down", null));

      List<Content> capped = newRetriever(5, 0.65f, scorer, 0.5, 2).retrieve(Query.from("q"));
      List<Content> all = newRetriever(5, 0.65f, scorer, 0.5, 0).retrieve(Query.from("q"));

      assertEquals(2, capped.size());
      assertTrue(capped.get(0).textSegment().text().contains("alpha"));
      assertTrue(capped.get(1).textSegment().text().contains("beta"));
      assertEquals(3, all.size());
    }

    @Test
    @DisplayName("applyReranking drops all chunks when every score is below minScore")
    void rerankingDropsAllWhenAllScoresLow() throws Exception {
      stubEmbedding();
      stubSearch(List.of(textPoint("wrong topic A", 0.8f), textPoint("wrong topic B", 0.7f)));

      TeiScoringModel scorer = mock(TeiScoringModel.class);
      when(scorer.scoreAll(any(), any())).thenReturn(List.of(0.02, 0.01));

      ContentRetriever retriever = newRetriever(5, 0.65f, scorer, 0.5);
      List<Content> result = retriever.retrieve(Query.from("Flash TV series"));

      assertTrue(result.isEmpty(), "all chunks below minScore must be dropped");
    }

    @Test
    @DisplayName("applyReranking returns survivors sorted by score descending")
    void rerankingSortsByScoreDescending() throws Exception {
      stubEmbedding();
      stubSearch(
          List.of(textPoint("alpha", 0.9f), textPoint("beta", 0.8f), textPoint("gamma", 0.7f)));

      TeiScoringModel scorer = mock(TeiScoringModel.class);
      when(scorer.scoreAll(any(), any())).thenReturn(List.of(0.6, 0.9, 0.8));

      ContentRetriever retriever = newRetriever(5, 0.65f, scorer, 0.5, 0);
      List<Content> result = retriever.retrieve(Query.from("query"));

      assertAll(
          () -> assertEquals(3, result.size()),
          () -> assertTrue(result.get(0).textSegment().text().contains("beta")),
          () -> assertTrue(result.get(1).textSegment().text().contains("gamma")),
          () -> assertTrue(result.get(2).textSegment().text().contains("alpha")));
    }

    @Test
    @DisplayName("applyReranking caps survivors at maxSurvivors when set")
    void rerankingCapsAtMaxSurvivors() throws Exception {
      stubEmbedding();
      stubSearch(
          List.of(
              textPoint("a", 0.9f),
              textPoint("b", 0.85f),
              textPoint("c", 0.8f),
              textPoint("d", 0.75f),
              textPoint("e", 0.7f)));

      TeiScoringModel scorer = mock(TeiScoringModel.class);
      when(scorer.scoreAll(any(), any())).thenReturn(List.of(0.9, 0.8, 0.7, 0.85, 0.75));

      ContentRetriever retriever = newRetriever(5, 0.65f, scorer, 0.5, 2);
      List<Content> result = retriever.retrieve(Query.from("query"));

      assertEquals(2, result.size(), "maxSurvivors=2 must cap the result to 2 chunks");
    }

    private Query withRewrite(String search, String rewrite) {
      dev.langchain4j.invocation.InvocationParameters params =
          new dev.langchain4j.invocation.InvocationParameters();
      params.put("searchText", search);
      params.put("searchRewrite", rewrite);
      return Query.from(
          "and 27?",
          new dev.langchain4j.rag.query.Metadata.Builder()
              .chatMessage(UserMessage.from("and 27?"))
              .chatMemory(List.of())
              .invocationContext(
                  dev.langchain4j.invocation.InvocationContext.builder()
                      .invocationParameters(params)
                      .build())
              .build());
    }

    @SuppressWarnings("unchecked")
    private void stubLanes(List<ScoredPoint> first, List<ScoredPoint> second) {
      when(qdrantClient.searchAsync(any(SearchPoints.class)))
          .thenReturn(Futures.immediateFuture(first), Futures.immediateFuture(second));
    }

    private static List<String> texts(List<Content> contents) {
      return contents.stream().map(c -> c.textSegment().text()).toList();
    }

    @Test
    @DisplayName(
        "two lanes: each reranked against its own query, a shared chunk keeps its best score")
    void twoLanes() throws Exception {
      stubEmbedding();
      stubLanes(
          List.of(textPoint("a", 0.6f), textPoint("shared", 0.55f)),
          List.of(textPoint("shared", 0.7f), textPoint("b", 0.65f)));
      TeiScoringModel scorer = mock(TeiScoringModel.class);
      when(scorer.scoreAll(any(), eq("rules"))).thenReturn(List.of(0.1, 0.75));
      when(scorer.scoreAll(any(), eq("JDK 27"))).thenReturn(List.of(0.95, 0.8));
      List<Content> kept =
          newRetriever(5, 0.3f, scorer, 0.7, 5).retrieve(withRewrite("rules", "JDK 27"));
      assertEquals(List.of("shared", "b"), texts(kept));
      verify(embeddingModel).embed("rules");
      verify(embeddingModel).embed("JDK 27");
    }

    @Test
    @DisplayName("two lanes are capped like one, and the gate looks at the better lane")
    void twoLanesCapAndGate() throws Exception {
      stubEmbedding();
      stubLanes(
          List.of(textPoint("weak", 0.45f)), List.of(textPoint("a", 0.8f), textPoint("b", 0.7f)));
      TeiScoringModel scorer = mock(TeiScoringModel.class);
      when(scorer.scoreAll(any(), eq("rules"))).thenReturn(List.of(0.9));
      when(scorer.scoreAll(any(), eq("JDK 27"))).thenReturn(List.of(0.95, 0.8));
      List<Content> kept =
          new QdrantDirectRetriever(
                  qdrantClient,
                  embeddingModel,
                  "documents",
                  5,
                  0.3f,
                  scorer,
                  0.7,
                  2,
                  0.5,
                  id -> java.util.Set.of())
              .retrieve(withRewrite("rules", "JDK 27"));
      assertEquals(List.of("a", "weak"), texts(kept));
    }

    @Test
    @DisplayName("two lanes without the reranker, or with it down: the first lane's chunks first")
    void twoLanesNoReranker() throws Exception {
      stubEmbedding();
      stubLanes(List.of(textPoint("a", 0.6f)), List.of(textPoint("a", 0.7f), textPoint("b", 0.6f)));
      assertEquals(
          List.of("a", "b"), texts(newRetriever(5, 0.3f).retrieve(withRewrite("rules", "JDK 27"))));
      stubLanes(List.of(textPoint("a", 0.6f)), List.of(textPoint("b", 0.7f), textPoint("c", 0.6f)));
      TeiScoringModel down = mock(TeiScoringModel.class);
      when(down.scoreAll(any(), any())).thenThrow(new TeiScoringModel.Unavailable("down", null));
      assertEquals(
          List.of("a", "b"),
          texts(newRetriever(5, 0.3f, down, 0.7, 2).retrieve(withRewrite("rules", "JDK 27"))));
      stubLanes(List.of(textPoint("a", 0.6f)), List.of(textPoint("b", 0.7f)));
      assertEquals(
          List.of("a", "b"),
          texts(newRetriever(5, 0.3f, down, 0.7, 0).retrieve(withRewrite("rules", "JDK 27"))));
    }

    @Test
    @DisplayName("a rewrite equal to the search text, blank, or with no hits is one lane")
    void oneLane() throws Exception {
      stubEmbedding();
      stubSearch(List.of(textPoint("a", 0.6f)));
      assertEquals(
          List.of("a"), texts(newRetriever(5, 0.3f).retrieve(withRewrite("same", "same"))));
      assertEquals(List.of("a"), texts(newRetriever(5, 0.3f).retrieve(withRewrite("rules", " "))));
      stubLanes(List.of(textPoint("a", 0.6f)), List.of());
      assertEquals(
          List.of("a"), texts(newRetriever(5, 0.3f).retrieve(withRewrite("rules", "JDK 27"))));
      stubSearch(List.of(textPoint("a", 0.6f)));
      assertEquals(List.of("a"), texts(newRetriever(5, 0.3f).retrieve(Query.from("plain"))));
    }

    @Test
    @DisplayName("an empty lane is skipped by the reranker")
    void emptyFirstLane() throws Exception {
      stubEmbedding();
      stubLanes(List.of(), List.of(textPoint("b", 0.7f)));
      TeiScoringModel scorer = mock(TeiScoringModel.class);
      when(scorer.scoreAll(any(), eq("JDK 27"))).thenReturn(List.of(0.9));
      assertEquals(
          List.of("b"),
          texts(newRetriever(5, 0.3f, scorer, 0.7, 0).retrieve(withRewrite("rules", "JDK 27"))));
    }
  }

  @Test
  @DisplayName("the reranker reads a chunk's document summary first (ingest-watcher#5)")
  void rerankerSeesSummary() {
    dev.langchain4j.data.segment.TextSegment plain =
        dev.langchain4j.data.segment.TextSegment.from("chunk");
    dev.langchain4j.data.segment.TextSegment noted =
        dev.langchain4j.data.segment.TextSegment.from(
            "chunk",
            dev.langchain4j.data.document.Metadata.from(
                java.util.Map.of(net.blantz.rag.RagContract.SUMMARY, " About Qdrant aliases. ")));
    dev.langchain4j.data.segment.TextSegment blank =
        dev.langchain4j.data.segment.TextSegment.from(
            "chunk",
            dev.langchain4j.data.document.Metadata.from(
                java.util.Map.of(net.blantz.rag.RagContract.SUMMARY, " ")));
    org.junit.jupiter.api.Assertions.assertSame(plain, QdrantDirectRetriever.withSummary(plain));
    org.junit.jupiter.api.Assertions.assertSame(blank, QdrantDirectRetriever.withSummary(blank));
    org.junit.jupiter.api.Assertions.assertEquals(
        "About Qdrant aliases.\nchunk", QdrantDirectRetriever.withSummary(noted).text());
  }
}
