package com.lantz.airouter.config;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.google.common.util.concurrent.Futures;
import com.lantz.airouter.plugins.PluginRegistry;
import com.lantz.airouter.rag.TeiScoringModel;
import com.lantz.airouter.registry.BackendRegistry;
import com.lantz.airouter.skills.SkillRegistry;
import com.lantz.mcpclient.ExternalMcpRegistry;
import com.lantz.mcpserver.pojo.ToolDefinition;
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
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

@ExtendWith(MockitoExtension.class)
@DisplayName("ClusterConfig")
class ClusterConfigTest {

  @Mock private BackendConfig backendConfig;
  @Mock private BackendRegistry backendRegistry;
  @Mock private ExternalMcpRegistry externalMcpRegistry;
  @Mock private PluginRegistry pluginRegistry;

  private ClusterConfig config;

  @BeforeEach
  void setUp() {
    config = new ClusterConfig();
    ReflectionTestUtils.setField(config, "backendConfig", backendConfig);
    ReflectionTestUtils.setField(config, "backendRegistry", backendRegistry);
    ReflectionTestUtils.setField(config, "externalMcpRegistry", externalMcpRegistry);
    ReflectionTestUtils.setField(config, "pluginRegistry", pluginRegistry);
    QdrantConfig qdrantConfig = new QdrantConfig();
    qdrantConfig.setHost("localhost");
    qdrantConfig.setPort(6334);
    qdrantConfig.setCollection("documents");
    ReflectionTestUtils.setField(config, "qdrantConfig", qdrantConfig);
    ReflectionTestUtils.setField(config, "rerankerConfig", new RerankerConfig());
    ReflectionTestUtils.setField(config, "retrieverConfig", new RetrieverConfig());
    // "skills" base holds only README.md (no SKILL.md) → empty registry, so getSystemMessage()
    // appends an empty catalogue by default. Tests that need a catalogue override this field.
    ReflectionTestUtils.setField(config, "skillRegistry", new SkillRegistry("skills"));
  }

  private static BackendConfig.Entry backend(String url, String model, String timeout) {
    BackendConfig.Entry b = new BackendConfig.Entry();
    b.setUrl(url);
    b.setDefaultModel(model);
    b.setTimeout(timeout);
    return b;
  }

  // ── LocalConfig surface ───────────────────────────────────────────────────

  @Test
  @DisplayName("getModelsList appends static role shortcuts to live registry models")
  void getModelsList() {
    when(backendRegistry.allModels())
        .thenReturn(List.<String[]>of(new String[] {"llama3.2", "Mac Pro"}));

    String[][] models = config.getModelsList();

    List<String> ids = java.util.Arrays.stream(models).map(m -> m[0]).toList();
    assertAll(
        () -> assertTrue(ids.contains("llama3.2"), "live model present"),
        () -> assertTrue(ids.contains("planner")),
        () -> assertTrue(ids.contains("coder")),
        () -> assertTrue(ids.contains("critic")),
        () -> assertTrue(ids.contains("review")),
        () -> assertTrue(ids.contains("rag")),
        () -> assertTrue(ids.contains("documents")),
        () -> assertTrue(ids.contains("fast")),
        () -> assertTrue(ids.contains("brainiac")),
        () -> assertTrue(ids.contains("auto")),
        // 1 live + 9 shortcuts
        () -> assertEquals(14, models.length));
  }

  @Test
  @DisplayName("allToolDefinitions concatenates the external MCP registry and plugin registry")
  void allToolDefinitions() {
    ToolDefinition externalTool =
        ToolDefinition.of("external_tool", "d", List.of(), p -> false, (a, k) -> null);
    ToolDefinition pluginTool =
        ToolDefinition.of("plugin_tool", "d", List.of(), p -> false, (a, k) -> null);
    when(externalMcpRegistry.allToolDefinitions()).thenReturn(List.of(externalTool));
    when(pluginRegistry.allToolDefinitions()).thenReturn(List.of(pluginTool));

    List<ToolDefinition> result = config.allToolDefinitions();

    assertAll(
        () -> assertEquals(2, result.size()),
        () -> assertTrue(result.contains(externalTool)),
        () -> assertTrue(result.contains(pluginTool)));
  }

  @Test
  @DisplayName("buildPromptMessage delegates to the external MCP registry")
  void buildPromptMessage() {
    ToolDefinition tool = mock(ToolDefinition.class);
    JsonNode args = mock(JsonNode.class);
    when(externalMcpRegistry.buildPromptMessage(tool, args)).thenReturn("prompt");
    assertEquals("prompt", config.buildPromptMessage(tool, args));
  }

  @Test
  @DisplayName("getDefaultModelUrl/Name/Timeout read from the fast backend")
  void defaultModelCoordinates() {
    when(backendConfig.findByRole("fast"))
        .thenReturn(Optional.of(backend("http://fast:11434", "qwen2.5:7b", "180s")));

    assertAll(
        () -> assertEquals("http://fast:11434", config.getDefaultModelUrl()),
        () -> assertEquals("qwen2.5:7b", config.getDefaultModelName()),
        () -> assertEquals("180s", config.getDefaultModelTimeout()));
  }

  @Test
  @DisplayName(
      "getSystemMessage returns the FastAgent prompt with no catalogue for an empty registry")
  void getSystemMessage() {
    String msg = config.getSystemMessage();
    assertAll(
        () -> assertNotNull(msg),
        () -> assertTrue(msg.contains("helpful general-purpose assistant")),
        () -> assertFalse(msg.contains("You have access to the following skills:")));
  }

  @Test
  @DisplayName("getSystemMessage appends the skill catalogue when the registry is non-empty")
  void getSystemMessageWithSkills() {
    ReflectionTestUtils.setField(config, "skillRegistry", new SkillRegistry("skills-fixtures"));
    String msg = config.getSystemMessage();
    assertAll(
        () -> assertTrue(msg.contains("helpful general-purpose assistant")),
        () -> assertTrue(msg.contains("You have access to the following skills:")),
        () -> assertTrue(msg.contains("- greeting: Greets the user warmly and politely")),
        () -> assertTrue(msg.contains("`activate_skill`")));
  }

  // ── Bean factory happy paths + exception paths ────────────────────────────

  @Test
  @DisplayName("requestLoggingFilter bean is constructed with the configured enabled flag")
  void requestLoggingFilterBean() {
    ReflectionTestUtils.setField(config, "logRequestsEnabled", false);
    RequestLoggingFilter filter = config.requestLoggingFilter();
    assertAll(
        () -> assertNotNull(filter),
        () -> assertEquals(false, ReflectionTestUtils.getField(filter, "enabled")));
  }

  @Test
  @DisplayName("plannerModel builds an OllamaChatModel from the plan backend")
  void plannerModelHappy() {
    when(backendConfig.findByRole("plan"))
        .thenReturn(Optional.of(backend("http://plan:11434", "llama3.2", "60s")));
    assertNotNull(config.plannerModel());
  }

  @Test
  @DisplayName("plannerModel throws when no plan backend is configured")
  void plannerModelMissing() {
    when(backendConfig.findByRole("plan")).thenReturn(Optional.empty());
    assertThrows(IllegalStateException.class, () -> config.plannerModel());
  }

  @Test
  @DisplayName("coderModel throws when no code backend is configured")
  void coderModelMissing() {
    when(backendConfig.findByRole("code")).thenReturn(Optional.empty());
    assertThrows(IllegalStateException.class, () -> config.coderModel());
  }

  @Test
  @DisplayName("coderStreamingModel throws when no code backend is configured")
  void coderStreamingModelMissing() {
    when(backendConfig.findByRole("code")).thenReturn(Optional.empty());
    assertThrows(IllegalStateException.class, () -> config.coderStreamingModel());
  }

  @Test
  @DisplayName("critic1Model throws when no review backend is configured")
  void critic1ModelMissing() {
    when(backendConfig.findByRole("review")).thenReturn(Optional.empty());
    assertThrows(IllegalStateException.class, () -> config.critic1Model());
  }

  @Test
  @DisplayName("critic1StreamingModel throws when no review backend is configured")
  void critic1StreamingModelMissing() {
    when(backendConfig.findByRole("review")).thenReturn(Optional.empty());
    assertThrows(IllegalStateException.class, () -> config.critic1StreamingModel());
  }

  @Test
  @DisplayName("critic2Model throws when fewer than two review backends exist")
  void critic2ModelMissing() {
    when(backendConfig.findByType("ollama")).thenReturn(List.of());
    assertThrows(IllegalStateException.class, () -> config.critic2Model());
  }

  @Test
  @DisplayName("critic2StreamingModel throws when fewer than two review backends exist")
  void critic2StreamingModelMissing() {
    when(backendConfig.findByType("ollama")).thenReturn(List.of());
    assertThrows(IllegalStateException.class, () -> config.critic2StreamingModel());
  }

  @Test
  @DisplayName("critic2Model picks the second review backend when two exist")
  void critic2ModelHappy() {
    BackendConfig.Entry review1 = backend("http://r1:11434", "qwen2.5:7b", "60s");
    review1.setRole("review");
    review1.setType("ollama");
    BackendConfig.Entry review2 = backend("http://r2:11434", "qwen2.5:7b", "60s");
    review2.setRole("review");
    review2.setType("ollama");
    when(backendConfig.findByType("ollama")).thenReturn(List.of(review1, review2));
    assertNotNull(config.critic2Model());
  }

  @Test
  @DisplayName("all four critic beans disable thinking (qwen3.6 otherwise spends numPredict on it)")
  void criticModelsDisableThinking() {
    BackendConfig.Entry review1 = backend("http://r1:11434", "qwen3.6:35b-mlx", "60s");
    review1.setRole("review");
    review1.setType("ollama");
    BackendConfig.Entry review2 = backend("http://r2:11434", "qwen3.6:35b-mlx", "60s");
    review2.setRole("review");
    review2.setType("ollama");
    when(backendConfig.findByRole("review")).thenReturn(Optional.of(review1));
    when(backendConfig.findByType("ollama")).thenReturn(List.of(review1, review2));
    assertAll(
        () -> assertEquals(Boolean.FALSE, think(config.critic1Model().defaultRequestParameters())),
        () ->
            assertEquals(
                Boolean.FALSE, think(config.critic1StreamingModel().defaultRequestParameters())),
        () -> assertEquals(Boolean.FALSE, think(config.critic2Model().defaultRequestParameters())),
        () ->
            assertEquals(
                Boolean.FALSE, think(config.critic2StreamingModel().defaultRequestParameters())));
  }

  private static Boolean think(dev.langchain4j.model.chat.request.ChatRequestParameters params) {
    return ((dev.langchain4j.model.ollama.OllamaChatRequestParameters) params).think();
  }

  @Test
  @DisplayName("fastStreamingModel mirrors the fast backend with thinking off")
  void fastStreamingModelBean() {
    when(backendConfig.findByRole("fast"))
        .thenReturn(Optional.of(backend("http://fast:11434", "qwen3.5:4b", "180s")));
    assertEquals(Boolean.FALSE, think(config.fastStreamingModel().defaultRequestParameters()));
  }

  @Test
  @DisplayName("strongStreamingModel is built from the brainiac backend")
  void strongStreamingModelBean() {
    when(backendConfig.findByRole("brainiac"))
        .thenReturn(Optional.of(backend("http://strong:11434", "gpt-oss:120b", "300s")));
    assertNotNull(config.strongStreamingModel());
  }

  @Test
  @DisplayName("strongStreamingModel throws when no brainiac backend is configured")
  void strongStreamingModelMissing() {
    when(backendConfig.findByRole("brainiac")).thenReturn(Optional.empty());
    assertThrows(IllegalStateException.class, () -> config.strongStreamingModel());
  }

  @Test
  @DisplayName("fastModel throws when no fast backend is configured")
  void fastModelMissing() {
    when(backendConfig.findByRole("fast")).thenReturn(Optional.empty());
    assertThrows(IllegalStateException.class, () -> config.fastModel());
  }

  @Test
  @DisplayName("qdrantClient skips the API key when none is configured (blank-key branch)")
  void qdrantClientWithoutApiKey() {
    QdrantConfig qc = new QdrantConfig();
    qc.setHost("localhost");
    qc.setPort(6334);
    qc.setApiKey("");
    ReflectionTestUtils.setField(config, "qdrantConfig", qc);
    // The gRPC client is built lazily (no connection until a call is made), so this is safe.
    QdrantClient client = config.qdrantClient();
    try {
      assertNotNull(client);
    } finally {
      client.close();
    }
  }

  @Test
  @DisplayName("qdrantClient skips the API key when it is null (null-key short-circuit branch)")
  void qdrantClientWithNullApiKey() {
    QdrantConfig qc = new QdrantConfig();
    qc.setHost("localhost");
    qc.setPort(6334);
    qc.setApiKey(null);
    ReflectionTestUtils.setField(config, "qdrantConfig", qc);
    QdrantClient client = config.qdrantClient();
    try {
      assertNotNull(client);
    } finally {
      client.close();
    }
  }

  @Test
  @DisplayName("qdrantClient applies the API key when one is configured (non-blank-key branch)")
  void qdrantClientWithApiKey() {
    QdrantConfig qc = new QdrantConfig();
    qc.setHost("localhost");
    qc.setPort(6334);
    qc.setApiKey("secret-key");
    ReflectionTestUtils.setField(config, "qdrantConfig", qc);
    QdrantClient client = config.qdrantClient();
    try {
      assertNotNull(client);
    } finally {
      client.close();
    }
  }

  // ── parseDuration ─────────────────────────────────────────────────────────

  @Nested
  @DisplayName("parseDuration")
  class ParseDuration {

    private Duration parse(String value) throws Exception {
      Method m = ClusterConfig.class.getDeclaredMethod("parseDuration", String.class);
      m.setAccessible(true);
      return (Duration) m.invoke(config, value);
    }

    @Test
    @DisplayName("parses a valid 'Ns' string")
    void valid() throws Exception {
      assertEquals(Duration.ofSeconds(180), parse("180s"));
    }

    @Test
    @DisplayName("falls back to 60s on a non-numeric 'Ns' string (NumberFormatException path)")
    void nonNumeric() throws Exception {
      assertEquals(Duration.ofSeconds(60), parse("abcs"));
    }

    @Test
    @DisplayName("falls back to 60s when the string does not end with 's'")
    void noSuffix() throws Exception {
      assertEquals(Duration.ofSeconds(60), parse("180"));
    }

    @Test
    @DisplayName("falls back to 60s on null")
    void nullValue() throws Exception {
      assertEquals(Duration.ofSeconds(60), parse(null));
    }
  }

  // ── buildScoringModel ─────────────────────────────────────────────────────

  @Nested
  @DisplayName("buildScoringModel")
  class BuildScoringModelTests {

    private TeiScoringModel invoke() throws Exception {
      Method m = ClusterConfig.class.getDeclaredMethod("buildScoringModel");
      m.setAccessible(true);
      return (TeiScoringModel) m.invoke(config);
    }

    private RerankerConfig rerankerCfg(boolean enabled, String baseUrl) {
      RerankerConfig rc = new RerankerConfig();
      rc.setEnabled(enabled);
      rc.setBaseUrl(baseUrl != null ? baseUrl : "");
      return rc;
    }

    @Test
    @DisplayName("returns null when reranker is disabled")
    void disabledReturnsNull() throws Exception {
      ReflectionTestUtils.setField(config, "rerankerConfig", rerankerCfg(false, ""));
      assertNull(invoke());
    }

    @Test
    @DisplayName("returns null when reranker is enabled but base URL is null")
    void enabledNullUrlReturnsNull() throws Exception {
      ReflectionTestUtils.setField(config, "rerankerConfig", rerankerCfg(true, null));
      assertNull(invoke());
    }

    @Test
    @DisplayName("returns null when reranker is enabled but base URL field is literally null")
    void enabledLiterallyNullUrlReturnsNull() throws Exception {
      RerankerConfig rc = new RerankerConfig();
      rc.setEnabled(true);
      rc.setBaseUrl(null);
      ReflectionTestUtils.setField(config, "rerankerConfig", rc);
      assertNull(invoke());
    }

    @Test
    @DisplayName("returns null when reranker is enabled but base URL is blank")
    void enabledBlankUrlReturnsNull() throws Exception {
      ReflectionTestUtils.setField(config, "rerankerConfig", rerankerCfg(true, "   "));
      assertNull(invoke());
    }

    @Test
    @DisplayName("returns a TeiScoringModel when reranker is enabled with a valid URL")
    void enabledWithValidUrlReturnsScoringModel() throws Exception {
      ReflectionTestUtils.setField(
          config, "rerankerConfig", rerankerCfg(true, "http://10.0.1.252:8090"));
      assertNotNull(invoke());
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

    @SuppressWarnings("unchecked")
    private ContentRetriever newRetriever(
        int maxResults,
        float minScore,
        TeiScoringModel scoringModel,
        double rerankerMinScore,
        int maxSurvivors)
        throws Exception {
      Class<?> cls = Class.forName("com.lantz.airouter.config.ClusterConfig$QdrantDirectRetriever");
      Constructor<?> ctor =
          cls.getDeclaredConstructor(
              QdrantClient.class,
              AllMiniLmL6V2EmbeddingModel.class,
              String.class,
              int.class,
              float.class,
              TeiScoringModel.class,
              double.class,
              int.class);
      ctor.setAccessible(true);
      return (ContentRetriever)
          ctor.newInstance(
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

    private ScoredPoint structPoint(String text, float score) {
      Struct struct =
          Struct.newBuilder()
              .putFields("text", Value.newBuilder().setStringValue(text).build())
              .build();
      return ScoredPoint.newBuilder()
          .setScore(score)
          .putPayload("text_segment", Value.newBuilder().setStructValue(struct).build())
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
          .thenReturn(Futures.immediateFuture(List.of(structPoint("Borg Queen", 0.9f))));
      ContentRetriever rag = config.ragRetriever(qdrantClient, embeddingModel);

      List<Content> none = rag.retrieve(Query.from("the Borg Queen"));
      List<Content> some = rag.retrieve(Query.from("the Borg Queen"));

      assertAll(
          () -> assertEquals(1, none.size()),
          () -> assertEquals(ClusterConfig.NO_MATCHING_DOCUMENTS, none.get(0).textSegment().text()),
          () -> assertEquals("Borg Queen", some.get(0).textSegment().text()));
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
    @DisplayName("maps struct-valued text_segment payloads to Content with metadata")
    void mapsStructResults() throws Exception {
      stubEmbedding();
      stubSearch(List.of(structPoint("hello world", 0.9f)));

      ContentRetriever retriever = newRetriever(5, 0.65f);
      List<Content> result = retriever.retrieve(Query.from("what is hello"));

      assertAll(
          () -> assertEquals(1, result.size()),
          () ->
              assertTrue(
                  result.get(0).textSegment().text().contains("hello world"),
                  "text extracted from struct"),
          () ->
              assertEquals("file.md", result.get(0).textSegment().metadata().getString("source")));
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
      stubSearch(List.of(noText, structPoint("kept", 0.7f)));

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
      stubSearch(List.of(structPoint("alpha", 0.9f), structPoint("beta", 0.7f)));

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
      stubSearch(List.of(structPoint("relevant", 0.9f), structPoint("irrelevant", 0.8f)));

      TeiScoringModel scorer = mock(TeiScoringModel.class);
      when(scorer.scoreAll(any(), any())).thenReturn(List.of(0.85, 0.03));

      ContentRetriever retriever = newRetriever(5, 0.65f, scorer, 0.5);
      List<Content> result = retriever.retrieve(Query.from("query"));

      assertAll(
          () -> assertEquals(1, result.size()),
          () -> assertTrue(result.get(0).textSegment().text().contains("relevant")));
    }

    @Test
    @DisplayName("applyReranking drops all chunks when every score is below minScore")
    void rerankingDropsAllWhenAllScoresLow() throws Exception {
      stubEmbedding();
      stubSearch(List.of(structPoint("wrong topic A", 0.8f), structPoint("wrong topic B", 0.7f)));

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
          List.of(
              structPoint("alpha", 0.9f), structPoint("beta", 0.8f), structPoint("gamma", 0.7f)));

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
              structPoint("a", 0.9f),
              structPoint("b", 0.85f),
              structPoint("c", 0.8f),
              structPoint("d", 0.75f),
              structPoint("e", 0.7f)));

      TeiScoringModel scorer = mock(TeiScoringModel.class);
      when(scorer.scoreAll(any(), any())).thenReturn(List.of(0.9, 0.8, 0.7, 0.85, 0.75));

      ContentRetriever retriever = newRetriever(5, 0.65f, scorer, 0.5, 2);
      List<Content> result = retriever.retrieve(Query.from("query"));

      assertEquals(2, result.size(), "maxSurvivors=2 must cap the result to 2 chunks");
    }
  }
}
