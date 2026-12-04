package com.lantz.airouter.wiring;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.common.util.concurrent.Futures;
import com.lantz.airouter.config.LogCapture;
import com.lantz.airouter.config.QdrantConfig;
import com.lantz.airouter.config.RerankerConfig;
import com.lantz.airouter.config.RetrieverConfig;
import com.lantz.airouter.gate.NodeGates;
import com.lantz.airouter.gate.Priority;
import com.lantz.airouter.rag.RagScope;
import com.lantz.airouter.registry.BackendConfig;
import com.lantz.airouter.registry.BackendRegistry;
import com.lantz.airouter.registry.FailoverChatModel;
import com.lantz.airouter.registry.FailoverChatModel.Member;
import com.lantz.airouter.registry.FailoverStreamingChatModel;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.http.client.HttpMethod;
import dev.langchain4j.http.client.HttpRequest;
import dev.langchain4j.internal.CurrentInvocation;
import dev.langchain4j.model.chat.Capability;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.ChatRequestOptions;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.embedding.onnx.allminilml6v2.AllMiniLmL6V2EmbeddingModel;
import dev.langchain4j.model.ollama.OllamaChatModel;
import dev.langchain4j.model.ollama.OllamaStreamingChatModel;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.rag.query.Query;
import io.qdrant.client.QdrantClient;
import io.qdrant.client.grpc.Points.SearchPoints;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;

/** Plain unit tests pinning how the model and retriever beans are wired. */
@DisplayName("model and retriever wiring")
class ModelWiringMutationTest {

  /** An address nothing listens on: a call that gets past the gate fails at once. */
  private static final String CLOSED = "http://127.0.0.1:1";

  private static BackendConfig.Entry ollama(final String id, final String role, final String m) {
    final BackendConfig.Entry b = new BackendConfig.Entry();
    b.setId(id);
    b.setRole(role);
    b.setUrl(CLOSED);
    b.setDefaultModel(m);
    b.setTimeout("5s");
    return b;
  }

  private static BackendConfig config(final BackendConfig.Entry... entries) {
    final BackendConfig c = new BackendConfig();
    c.setBackends(List.of(entries));
    return c;
  }

  @SuppressWarnings("unchecked")
  private static <T> ObjectProvider<T> provider(final T value) {
    final ObjectProvider<T> p = mock(ObjectProvider.class);
    when(p.getIfAvailable()).thenReturn(value);
    return p;
  }

  /** Gates that refuse every call, so a gated call never reaches the network. */
  private static NodeGates refusing() throws InterruptedException {
    final NodeGates gates = mock(NodeGates.class);
    when(gates.acquire(anyString(), any(), any(Priority.class)))
        .thenThrow(new IllegalStateException("gated"));
    return gates;
  }

  @Nested
  @DisplayName("ModelBeans")
  class Beans {

    private final BackendRegistry registry = mock(BackendRegistry.class);

    @Test
    @DisplayName("a role with one backend among others' gets the plain models")
    void oneBackendPerRole() {
      final ModelBeans beans =
          new ModelBeans(
              config(ollama("p", "plan", "m-plan"), ollama("c", "code", "m-code")), registry, null);
      final ChatModel planner = beans.plannerModel();
      assertInstanceOf(OllamaChatModel.class, planner);
      assertEquals("m-plan", planner.defaultRequestParameters().modelName());
      final StreamingChatModel streaming = beans.plannerStreamingModel();
      assertInstanceOf(OllamaStreamingChatModel.class, streaming);
      assertEquals("m-plan", streaming.defaultRequestParameters().modelName());
    }

    @Test
    @DisplayName("a role's backend without a URL is left out")
    void noUrlLeftOut() {
      final BackendConfig.Entry off = ollama("off", "plan", "m-off");
      off.setUrl(null);
      final ModelBeans beans =
          new ModelBeans(config(off, ollama("p", "plan", "m-plan")), registry, null);
      final ChatModel planner = beans.plannerModel();
      assertInstanceOf(OllamaChatModel.class, planner);
      assertEquals("m-plan", planner.defaultRequestParameters().modelName());
    }

    @Test
    @DisplayName("critics come from the review backends only")
    void criticsAreReviewBackends() {
      final ModelBeans beans =
          new ModelBeans(
              config(ollama("f", "fast", "m-fast"), ollama("r", "review", "m-review")),
              registry,
              null);
      assertEquals("m-review", beans.critic1Model().defaultRequestParameters().modelName());
    }

    @Test
    @DisplayName("the models' calls wait in the node gates when there are some")
    void gated() throws Exception {
      final NodeGates gates = refusing();
      final ModelBeans beans =
          new ModelBeans(config(ollama("p", "plan", "m-plan")), registry, provider(gates));
      assertThrows(RuntimeException.class, () -> beans.plannerModel().chat("hi"));
      verify(gates, atLeastOnce()).acquire(anyString(), any(), any(Priority.class));
    }
  }

  @Nested
  @DisplayName("OllamaModelFactory")
  class Factory {

    private final HttpRequest request =
        HttpRequest.builder()
            .method(HttpMethod.POST)
            .url(CLOSED + "/api/chat")
            .addHeader("Content-Type", "application/json")
            .body("{\"model\":\"m\"}")
            .build();

    @Test
    @DisplayName("the HTTP client waits in the gates, or in none without them")
    void httpClient() throws Exception {
      final NodeGates gates = refusing();
      final BackendConfig.Entry b = ollama("p", "plan", "m");
      final var builder = OllamaModelFactory.httpClientBuilder(gates, b);
      assertNotNull(builder);
      final var gated = builder.build();
      final IllegalStateException e =
          assertThrows(IllegalStateException.class, () -> gated.execute(request));
      assertEquals("gated", e.getMessage());
      final var ungated = OllamaModelFactory.httpClientBuilder(null, b).build();
      final RuntimeException refused =
          assertThrows(RuntimeException.class, () -> ungated.execute(request));
      assertFalse(refused instanceof NullPointerException, refused.toString());
    }

    @Test
    @DisplayName("a role's blocking model waits in the gates")
    void chatIsGated() throws Exception {
      final NodeGates gates = refusing();
      final OllamaChatModel model =
          OllamaModelFactory.chat(
              "x", ollama("p", "plan", "m"), OllamaModelFactory.Role.PLANNER, gates);
      assertThrows(RuntimeException.class, () -> model.chat("hi"));
      verify(gates, atLeastOnce()).acquire(anyString(), any(), any(Priority.class));
    }

    @Test
    @DisplayName("each model bean is logged with its model and URL")
    void logsBeans() {
      try (LogCapture log = new LogCapture(OllamaModelFactory.class)) {
        OllamaModelFactory.chat(
            "chatBean", ollama("p", "plan", "m1"), OllamaModelFactory.Role.PLANNER, null);
        OllamaModelFactory.streaming(
            "streamBean", ollama("p", "plan", "m2"), OllamaModelFactory.Role.PLANNER, null);
        assertTrue(log.lines().stream().anyMatch(l -> l.contains("chatBean") && l.contains("m1")));
        assertTrue(
            log.lines().stream().anyMatch(l -> l.contains("streamBean") && l.contains("m2")));
      }
    }
  }

  @Nested
  @DisplayName("failover models")
  class Failover {

    private final BackendRegistry registry = mock(BackendRegistry.class);
    private final ChatRequest request =
        ChatRequest.builder().messages(List.of(UserMessage.from("hi"))).build();

    @Test
    @DisplayName("the caller's options reach the backend")
    void optionsPassOn() {
      when(registry.isHealthy(any())).thenReturn(true);
      final ChatModel m = mock(ChatModel.class);
      final ChatRequestOptions options = ChatRequestOptions.builder().build();
      final ChatResponse withOptions =
          ChatResponse.builder().aiMessage(AiMessage.from("options")).build();
      when(m.chat(request, options)).thenReturn(withOptions);
      when(m.chat(request))
          .thenReturn(ChatResponse.builder().aiMessage(AiMessage.from("plain")).build());
      final FailoverChatModel model =
          new FailoverChatModel("plan", List.of(new Member<>("a", m)), registry);
      assertSame(withOptions, model.chat(request, options));
    }

    @Test
    @DisplayName("the streaming twin reports the first backend's capabilities")
    void capabilities() {
      final StreamingChatModel first = mock(StreamingChatModel.class);
      when(first.supportedCapabilities())
          .thenReturn(Set.of(Capability.RESPONSE_FORMAT_JSON_SCHEMA));
      assertEquals(
          Set.of(Capability.RESPONSE_FORMAT_JSON_SCHEMA),
          new FailoverStreamingChatModel("fast", List.of(new Member<>("a", first)), registry)
              .supportedCapabilities());
    }

    @Test
    @DisplayName("options naming an invocation are rebuilt, keeping it and their attributes")
    void invocationOptions() {
      final UUID id = UUID.randomUUID();
      final ChatRequestOptions named =
          ChatRequestOptions.builder().addListenerAttribute("k", "v").invocationId(id).build();
      final ChatRequestOptions carried = FailoverStreamingChatModel.withInvocation(named);
      assertNotSame(named, carried);
      assertEquals(id, carried.invocationId());
      assertEquals("v", carried.listenerAttributes().get("k"));
      final UUID outer = UUID.randomUUID();
      assertEquals(
          id,
          CurrentInvocation.callWithId(
                  outer, () -> FailoverStreamingChatModel.withInvocation(named))
              .invocationId());
    }
  }

  @Nested
  @DisplayName("RagBeans")
  class Rag {

    private final QdrantClient qdrant = mock(QdrantClient.class);
    private final AllMiniLmL6V2EmbeddingModel embedding = mock(AllMiniLmL6V2EmbeddingModel.class);

    private static QdrantConfig qdrantConfig() {
      final QdrantConfig q = new QdrantConfig();
      q.setHost("localhost");
      q.setPort(6334);
      q.setCollection("documents");
      return q;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void stub() {
      when(embedding.embed(anyString()))
          .thenReturn((Response) Response.from(Embedding.from(new float[] {0.1f, 0.2f})));
      when(qdrant.searchAsync(any(SearchPoints.class)))
          .thenReturn(Futures.immediateFuture(List.of()));
    }

    private Query inSession(final String text) {
      return Query.from(
          text,
          new dev.langchain4j.rag.query.Metadata.Builder()
              .chatMessage(UserMessage.from(text))
              .invocationContext(
                  dev.langchain4j.invocation.InvocationContext.builder().chatMemoryId("s").build())
              .build());
    }

    @Test
    @DisplayName("the RAG scope's sources filter the search")
    void scoped() {
      stub();
      final RagScope scope = mock(RagScope.class);
      when(scope.sourcesFor("s")).thenReturn(Set.of("baeldung"));
      new RagBeans(qdrantConfig(), new RerankerConfig(), new RetrieverConfig(), provider(scope))
          .ragRetriever(qdrant, embedding)
          .retrieve(inSession("x"));
      final ArgumentCaptor<SearchPoints> req = ArgumentCaptor.forClass(SearchPoints.class);
      verify(qdrant).searchAsync(req.capture());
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

    private Object credentials(final String apiKey) {
      final QdrantConfig q = qdrantConfig();
      q.setApiKey(apiKey);
      try (QdrantClient client =
          new RagBeans(q, new RerankerConfig(), new RetrieverConfig(), null).qdrantClient()) {
        return client.grpcClient().points().getCallOptions().getCredentials();
      }
    }

    @Test
    @DisplayName("the Qdrant client sends the API key only when one is set")
    void apiKey() {
      assertNotNull(credentials("key"));
      assertEquals(null, credentials(""));
      assertEquals(null, credentials(" "));
      assertEquals(null, credentials(null));
    }

    @Test
    @DisplayName("the general retriever is built")
    void general() {
      stub();
      assertTrue(
          new RagBeans(qdrantConfig(), new RerankerConfig(), new RetrieverConfig(), null)
              .generalRetriever(qdrant, embedding)
              .retrieve(Query.from("x"))
              .isEmpty());
    }

    @Test
    @DisplayName("a disabled reranker is off even with a URL")
    void disabledReranker() {
      final RerankerConfig rc = new RerankerConfig();
      rc.setEnabled(false);
      rc.setBaseUrl("http://h:8090");
      assertEquals(
          null, new RagBeans(qdrantConfig(), rc, new RetrieverConfig(), null).scoringModel());
    }

    @Test
    @DisplayName("the embedding model is warmed up and its load time logged")
    void embeddingModel() {
      try (LogCapture log = new LogCapture(RagBeans.class)) {
        final AllMiniLmL6V2EmbeddingModel model =
            new RagBeans(qdrantConfig(), new RerankerConfig(), new RetrieverConfig(), null)
                .embeddingModel();
        assertEquals(384, model.embed("hello").content().vector().length);
        final Matcher ms =
            log.lines().stream()
                .map(Pattern.compile("dim=384 in (\\d+)ms")::matcher)
                .filter(Matcher::find)
                .findFirst()
                .orElseThrow();
        assertTrue(Long.parseLong(ms.group(1)) < 600_000, ms.group());
      }
    }
  }
}
