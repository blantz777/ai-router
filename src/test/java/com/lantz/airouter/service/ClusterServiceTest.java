package com.lantz.airouter.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lantz.airouter.TestTokenStream;
import com.lantz.airouter.agents.*;
import com.lantz.airouter.classifier.FollowUp;
import com.lantz.airouter.classifier.PromptClassifier;
import com.lantz.airouter.memory.PendingToolCallStore;
import com.lantz.airouter.memory.SessionMemoryStore;
import com.lantz.airouter.provider.ProxyService;
import com.lantz.airouter.rag.RagProbe;
import com.lantz.airouter.registry.BackendEntry;
import com.lantz.airouter.registry.BackendRegistry;
import com.lantz.airouter.registry.BackendType;
import com.lantz.airouter.tools.ClusterToolDefinition;
import com.lantz.airouter.utils.ToolMode;
import com.lantz.mcpserver.config.McpToolProvider;
import com.lantz.protocol.interfaces.ChatTurn;
import com.lantz.protocol.interfaces.LocalConfig;
import com.lantz.protocol.utils.MissingToolArgumentsException;
import com.lantz.protocol.utils.ProtocolUtils;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.rag.content.Content;
import dev.langchain4j.service.Result;
import dev.langchain4j.service.tool.ToolExecution;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
@DisplayName("ClusterService")
class ClusterServiceTest {

  @Mock private PlannerAgent plannerAgent;
  @Mock private CoderAgent coderAgent;
  @Mock private Critic1Agent critic1Agent;
  @Mock private Critic2Agent critic2Agent;
  @Mock private RagAgent ragAgent;
  @Mock private FastAgent fastAgent;
  @Mock private StrongAgent strongAgent;
  @Mock private McpToolProvider mcpTools;
  @Mock private LocalConfig localConfig;
  @Mock private ProtocolUtils protocolUtils;
  @Mock private BackendRegistry backendRegistry;
  @Mock private ProxyService proxyService;
  @Mock private PromptClassifier promptClassifier;
  @Mock private GroqService groqVerifier;
  @Mock private GeminiCloudService geminiService;
  @Mock private AnthropicCloudService anthropicCloudService;
  @Mock private RagProbe ragProbe;

  private ClusterService service;

  @BeforeEach
  void setUp() {
    service = build(false, false, null, "groq");
  }

  private ClusterService build(
      boolean autoUpgrade, boolean verifyStrong, GroqService gv, String brainiacProvider) {
    return new ClusterService(
        plannerAgent,
        coderAgent,
        critic1Agent,
        critic2Agent,
        ragAgent,
        fastAgent,
        strongAgent,
        mcpTools,
        localConfig,
        protocolUtils,
        new ObjectMapper(),
        backendRegistry,
        proxyService,
        promptClassifier,
        gv,
        geminiService,
        anthropicCloudService,
        autoUpgrade,
        verifyStrong,
        brainiacProvider);
  }

  /** Builds a service instance with {@code cluster.routing.auto-upgrade=true}. */
  private ClusterService autoUpgradeService() {
    return build(true, false, null, "groq");
  }

  /** Builds an auto-upgrade service with {@link #ragProbe} injected, as Spring would. */
  /** A StrongAgent result with no retrieved chunks or tool calls (so verification runs). */
  private static Result<String> strongResult(String text) {
    return Result.<String>builder()
        .content(text)
        .sources(List.of())
        .toolExecutions(List.of())
        .build();
  }

  private ClusterService probeService() throws Exception {
    ClusterService svc = autoUpgradeService();
    Field f = ClusterService.class.getDeclaredField("ragProbe");
    f.setAccessible(true);
    f.set(svc, ragProbe);
    return svc;
  }

  /** Builds a service instance with both auto-upgrade and strong verification enabled (critic1). */
  private ClusterService verifiedService() {
    return build(true, true, null, "groq");
  }

  /** Builds a service instance with auto-upgrade, verification, and Groq enabled. */
  private ClusterService verifiedGroqService() {
    when(groqVerifier.isEnabled()).thenReturn(true);
    return build(true, true, groqVerifier, "groq");
  }

  private static BackendEntry ollamaBackend(String id, String defaultModel, String role) {
    return new BackendEntry(
        id, "http://host:11434", BackendType.OLLAMA, role, "", id, defaultModel, "120s");
  }

  private static BackendEntry cloudBackend(String id, BackendType type) {
    return new BackendEntry(id, "http://host", type, "fast", "key", id, "cloud-model", "120s");
  }

  // ── dispatch ──────────────────────────────────────────────────────────────

  @Nested
  @DisplayName("dispatch")
  class Dispatch {

    @BeforeEach
    void noToolMatch() {
      when(mcpTools.findMcpTool(anyString())).thenReturn(null);
    }

    @Test
    @DisplayName("routes planner alias to PlannerAgent")
    void routesToPlanner() {
      when(plannerAgent.plan(anyString(), anyString())).thenReturn("plan result");
      String result = service.dispatch("make a plan", "planner", "sess1");
      assertAll(
          () -> assertEquals("plan result", result),
          () -> verify(plannerAgent).plan("sess1", "make a plan"));
    }

    @Test
    @DisplayName("routes coder alias to CoderAgent")
    void routesToCoder() {
      when(coderAgent.code(anyString(), anyString())).thenReturn(TestTokenStream.of("code result"));
      String result = service.dispatch("write code", "coder", "sess2");
      assertAll(
          () -> assertEquals("code result", result),
          () -> verify(coderAgent).code("sess2", "write code"));
    }

    @Test
    @DisplayName("routes rag alias to RagAgent")
    void routesToRag() {
      when(ragAgent.answer(anyString(), anyString(), any())).thenReturn("rag result");
      String result = service.dispatch("what does the doc say", "rag", "sess3");
      assertAll(
          () -> assertEquals("rag result", result),
          () -> verify(ragAgent).answer(eq("sess3"), eq("what does the doc say"), any()));
    }

    @Test
    @DisplayName("routes 'fast' alias to FastAgent")
    void routesFastToFastAgent() {
      when(fastAgent.chat(anyString(), anyString())).thenReturn("fast result");
      String result = service.dispatch("hello", "fast", "sess4");
      assertAll(
          () -> assertEquals("fast result", result),
          () -> verify(fastAgent).chat("sess4", "hello"));
    }

    @Test
    @DisplayName("routes unknown model to FastAgent (registry miss)")
    void routesUnknownToFastAgent() {
      when(localConfig.getDefaultModelName()).thenReturn("qwen2.5:7b");
      when(fastAgent.chat(anyString(), anyString())).thenReturn("fast fallback");
      String result = service.dispatch("hello", "unknown-model-xyz", "sess5");
      assertAll(
          () -> assertEquals("fast fallback", result),
          () -> verify(fastAgent).chat("sess5", "hello"));
    }

    @Test
    @DisplayName("routes null model hint to FastAgent")
    void routesNullModelHint() {
      when(localConfig.getDefaultModelName()).thenReturn("qwen2.5:7b");
      when(fastAgent.chat(anyString(), anyString())).thenReturn("fast default");
      String result = service.dispatch("hello", null, "sess6");
      assertEquals("fast default", result);
    }

    @Test
    @DisplayName("generates random session id when sessionId is null")
    void generatesSessionIdWhenNull() {
      when(localConfig.getDefaultModelName()).thenReturn("qwen2.5:7b");
      when(fastAgent.chat(anyString(), anyString())).thenReturn("ok");
      service.dispatch("hello", null, null);
      verify(fastAgent).chat(argThat(id -> id != null && !id.isEmpty()), eq("hello"));
    }

    @Test
    @DisplayName("routes review alias to parallelCriticReview")
    void routesToReview() {
      when(critic1Agent.review(anyString(), anyString()))
          .thenReturn(TestTokenStream.of("c1 review"));
      when(critic2Agent.review(anyString(), anyString()))
          .thenReturn(TestTokenStream.of("c2 review"));
      String result = service.dispatch("review this code", "review", "sess7");
      assertAll(
          () -> assertTrue(result.contains("Critic 1")),
          () -> assertTrue(result.contains("Critic 2")));
    }

    @Test
    @DisplayName("Claude model name routes to FastAgent (no alias entry)")
    void claudeModelRoutesToFastAgent() {
      when(localConfig.getDefaultModelName()).thenReturn("qwen2.5:7b");
      when(fastAgent.chat(anyString(), anyString())).thenReturn("fast response");
      String result = service.dispatch("hello", "claude-sonnet-4-6", "sess8");
      assertAll(
          () -> assertEquals("fast response", result),
          () -> verify(fastAgent).chat("sess8", "hello"),
          () -> verifyNoInteractions(plannerAgent, coderAgent));
    }
  }

  // ── resolveSpecialistCategory ─────────────────────────────────────────────

  @Nested
  @DisplayName("resolveSpecialistCategory")
  class ResolveSpecialistCategory {

    @Test
    @DisplayName("returns category for specialist alias")
    void specialistAlias() {
      assertEquals("plan", service.resolveSpecialistCategory("planner"));
    }

    @Test
    @DisplayName("returns null for fast alias")
    void fastAlias() {
      assertNull(service.resolveSpecialistCategory("fast"));
    }

    @Test
    @DisplayName("returns null for auto alias")
    void autoAlias() {
      assertNull(service.resolveSpecialistCategory("auto"));
    }

    @Test
    @DisplayName("returns null for unknown alias")
    void unknownAlias() {
      assertNull(service.resolveSpecialistCategory("unknown-xyz"));
    }

    @Test
    @DisplayName("returns null when model hint is null")
    void nullModelHint() {
      assertNull(service.resolveSpecialistCategory(null));
    }

    @Test
    @DisplayName("returns null for Claude model name")
    void claudeModelName() {
      assertNull(service.resolveSpecialistCategory("claude-opus-4-6"));
    }

    @Test
    @DisplayName("all specialist aliases resolve correctly")
    void allSpecialistAliases() {
      assertAll(
          () -> assertEquals("plan", service.resolveSpecialistCategory("planner")),
          () -> assertEquals("code", service.resolveSpecialistCategory("coder")),
          () -> assertEquals("review", service.resolveSpecialistCategory("review")),
          () -> assertEquals("review", service.resolveSpecialistCategory("critic")),
          () -> assertEquals("rag", service.resolveSpecialistCategory("rag")),
          () -> assertEquals("rag", service.resolveSpecialistCategory("documents")));
    }
  }

  // ── resolveStreamingCategory ──────────────────────────────────────────────

  @Nested
  @DisplayName("resolveStreamingCategory")
  class ResolveStreamingCategory {

    @Test
    @DisplayName("auto classified as a specialist returns that category")
    void autoSpecialist() {
      when(promptClassifier.classify("write a function to sort")).thenReturn("code");
      assertEquals("code", service.resolveStreamingCategory("AUTO", "write a function to sort"));
    }

    @Test
    @DisplayName("with a session, a follow-up is classified and probed with the previous question")
    void followUpRoutedWithPreviousQuestion() throws Exception {
      ClusterService svc = probeService();
      SessionMemoryStore store = new SessionMemoryStore(30);
      Field f = ClusterService.class.getDeclaredField("sessionMemoryStore");
      f.setAccessible(true);
      f.set(svc, store);
      svc.useClientHistory(
          "sess-fu",
          List.of(
              new ChatTurn("user", "What does IDIC stand for?"),
              new ChatTurn("assistant", "Infinite Diversity in Infinite Combinations.")));
      String joined = "What does IDIC stand for?\nWhat does its symbol look like?";
      when(promptClassifier.classify(joined)).thenReturn("probe");
      when(ragProbe.hasRelevantDocuments(
              "What does IDIC stand for?\nInfinite Diversity in Infinite Combinations.\n"
                  + "What does its symbol look like?"))
          .thenReturn(true);

      assertEquals(
          "rag",
          svc.resolveStreamingCategory("auto", "What does its symbol look like?", "sess-fu"));
    }

    @Test
    @DisplayName("without a session store the prompt is classified as is")
    void noStoreClassifiesPrompt() {
      when(promptClassifier.classify("what does its symbol look like?")).thenReturn("fast");
      assertNull(
          service.resolveStreamingCategory("auto", "what does its symbol look like?", "sess-x"));
    }

    @Test
    @DisplayName("auto classified as fast returns null (live fast stream)")
    void autoFast() {
      when(promptClassifier.classify("hello")).thenReturn("fast");
      assertNull(service.resolveStreamingCategory("auto", "hello"));
    }

    @Test
    @DisplayName("auto probe with a knowledge-base match returns rag")
    void autoProbeRag() throws Exception {
      ClusterService svc = probeService();
      when(promptClassifier.classify("What is IDIC?")).thenReturn("probe");
      when(ragProbe.hasRelevantDocuments("What is IDIC?")).thenReturn(true);
      assertEquals("rag", svc.resolveStreamingCategory("auto", "What is IDIC?"));
    }

    @Test
    @DisplayName("non-auto hints resolve without classifying the prompt")
    void nonAutoUsesAliasOnly() {
      assertAll(
          () -> assertEquals("plan", service.resolveStreamingCategory("planner", "x")),
          () -> assertNull(service.resolveStreamingCategory("fast", "x")),
          () -> assertNull(service.resolveStreamingCategory(null, "x")));
      verifyNoInteractions(promptClassifier);
    }
  }

  // ── fastStreamModel / isKnownModel ────────────────────────────────────────

  @Nested
  @DisplayName("fastStreamModel")
  class FastStreamModel {

    private static final String FAST_URL = "http://fast:11434";

    private BackendEntry backendAt(String url) {
      return new BackendEntry("b", url, BackendType.OLLAMA, "fast", "", "b", "m", "120s");
    }

    @Test
    @DisplayName("null and blank hints are empty")
    void nullOrBlank() {
      assertAll(
          () -> assertTrue(service.fastStreamModel(null).isEmpty()),
          () -> assertTrue(service.fastStreamModel("  ").isEmpty()));
    }

    @Test
    @DisplayName("fast and auto aliases resolve to the fast backend's default model")
    void fastAndAutoAliases() {
      when(localConfig.getDefaultModelName()).thenReturn("qwen3.5:4b");
      assertAll(
          () -> assertEquals(Optional.of("qwen3.5:4b"), service.fastStreamModel("fast")),
          () -> assertEquals(Optional.of("qwen3.5:4b"), service.fastStreamModel("AUTO")));
    }

    @Test
    @DisplayName("other aliases are not streamed from the fast node")
    void otherAlias() {
      assertTrue(service.fastStreamModel("coder").isEmpty());
    }

    @Test
    @DisplayName("a model served on the fast node streams as-is")
    void modelOnFastNode() {
      when(localConfig.getDefaultModelUrl()).thenReturn(FAST_URL);
      when(backendRegistry.resolve("qwen3.5:4b")).thenReturn(List.of(backendAt(FAST_URL)));
      assertEquals(Optional.of("qwen3.5:4b"), service.fastStreamModel("qwen3.5:4b"));
    }

    @Test
    @DisplayName("a model only on another node, or unknown, is empty")
    void modelElsewhereOrUnknown() {
      when(localConfig.getDefaultModelUrl()).thenReturn(FAST_URL);
      when(backendRegistry.resolve("gpt-oss:120b"))
          .thenReturn(List.of(backendAt("http://strong:11434")));
      when(backendRegistry.resolve("nope")).thenReturn(List.of());
      assertAll(
          () -> assertTrue(service.fastStreamModel("gpt-oss:120b").isEmpty()),
          () -> assertTrue(service.fastStreamModel("nope").isEmpty()));
    }
  }

  @Nested
  @DisplayName("isKnownModel")
  class IsKnownModel {

    @Test
    @DisplayName("null and blank hints are unknown")
    void nullOrBlank() {
      assertAll(
          () -> assertFalse(service.isKnownModel(null)),
          () -> assertFalse(service.isKnownModel("")));
    }

    @Test
    @DisplayName("short aliases are known without a registry lookup")
    void alias() {
      assertTrue(service.isKnownModel("Brainiac"));
      verify(backendRegistry, never()).resolve(anyString());
    }

    @Test
    @DisplayName("registry models are known; unrecognised names are not")
    void registryModel() {
      when(backendRegistry.resolve("gpt-oss:120b"))
          .thenReturn(List.of(ollamaBackend("strong", "gpt-oss:120b", "brainiac")));
      when(backendRegistry.resolve("reins-default")).thenReturn(List.of());
      assertAll(
          () -> assertTrue(service.isKnownModel("gpt-oss:120b")),
          () -> assertFalse(service.isKnownModel("reins-default")));
    }
  }

  // ── streamByCategory ──────────────────────────────────────────────────────

  @Nested
  @DisplayName("streamByCategory")
  class StreamByCategory {

    private final List<String> pieces = new ArrayList<>();

    @Test
    @DisplayName("rag streams each piece from RagAgent.answerStream, in order")
    void ragStreamsPieces() {
      when(ragAgent.answerStream(eq("sid"), eq("What is IDIC?"), any()))
          .thenReturn(TestTokenStream.of("Infinite ", "Diversity"));

      service.streamByCategory("rag", "sid", "What is IDIC?", pieces::add);

      assertAll(
          () -> assertEquals(List.of("Infinite ", "Diversity"), pieces),
          () -> verify(ragAgent, never()).answer(anyString(), anyString(), any()));
    }

    @Test
    @DisplayName("a null session id gets a generated one")
    void nullSessionId() {
      when(ragAgent.answerStream(anyString(), eq("q"), any())).thenReturn(TestTokenStream.of("a"));
      service.streamByCategory("rag", null, "q", pieces::add);
      assertEquals(List.of("a"), pieces);
    }

    @Test
    @DisplayName("other categories go through routeByCategory as one piece")
    void otherCategoryIsOnePiece() {
      when(plannerAgent.plan("sid", "task")).thenReturn("plan out");
      service.streamByCategory("plan", "sid", "task", pieces::add);
      assertAll(
          () -> assertEquals(List.of("plan out"), pieces), () -> verifyNoInteractions(ragAgent));
    }

    @Test
    @DisplayName("a prompt answered by an MCP tool arrives as one piece, without RagAgent")
    void toolResultIsOnePiece() throws Exception {
      ObjectNode args = new ObjectMapper().createObjectNode();
      ArrayNode toolResult = new ObjectMapper().createArrayNode();
      when(mcpTools.findMcpTool("draw a cat")).thenReturn("generate_image");
      when(protocolUtils.buildToolArguments(any(), any(), any(), any())).thenReturn(args);
      when(mcpTools.dispatchToolCall(any(), any(), any())).thenReturn(toolResult);
      when(protocolUtils.extractTextFromToolResult(toolResult))
          .thenReturn("Image generated successfully\nURL: http://host/img.png");

      service.streamByCategory("rag", "sid", "draw a cat", pieces::add);

      assertAll(
          () -> assertEquals(1, pieces.size()),
          () -> assertTrue(pieces.get(0).contains("http://host/img.png")),
          () -> verifyNoInteractions(ragAgent));
    }

    @Test
    @DisplayName("a stream error surfaces as IllegalStateException")
    void streamError() {
      when(ragAgent.answerStream(eq("sid"), eq("q"), any()))
          .thenReturn(TestTokenStream.failing(new RuntimeException("ollama down")));
      IllegalStateException e =
          assertThrows(
              IllegalStateException.class,
              () -> service.streamByCategory("rag", "sid", "q", pieces::add));
      assertTrue(e.getMessage().contains("ollama down"));
    }

    @Test
    @DisplayName("an interrupted wait surfaces as IllegalStateException and keeps the flag")
    void interrupted() {
      when(ragAgent.answerStream(eq("sid"), eq("q"), any())).thenReturn(TestTokenStream.pending());
      Thread.currentThread().interrupt();
      try {
        assertThrows(
            IllegalStateException.class,
            () -> service.streamByCategory("rag", "sid", "q", pieces::add));
        assertTrue(Thread.currentThread().isInterrupted());
      } finally {
        Thread.interrupted();
      }
    }
  }

  // ── routeByCategory ───────────────────────────────────────────────────────

  @Nested
  @DisplayName("routeByCategory")
  class RouteByCategory {

    @Test
    @DisplayName("code category calls coderAgent")
    void codeCategory() {
      when(coderAgent.code("sid", "spec")).thenReturn(TestTokenStream.of("code out"));
      assertEquals("code out", service.routeByCategory("code", "sid", "spec"));
    }

    @Test
    @DisplayName("plan category calls plannerAgent")
    void planCategory() {
      when(plannerAgent.plan("sid", "task")).thenReturn("plan out");
      assertEquals("plan out", service.routeByCategory("plan", "sid", "task"));
    }

    @Test
    @DisplayName("rag category calls ragAgent")
    void ragCategory() {
      when(ragAgent.answer(eq("sid"), eq("q"), any())).thenReturn("rag out");
      assertEquals("rag out", service.routeByCategory("rag", "sid", "q"));
    }

    @Test
    @DisplayName("review category calls both critics in parallel")
    void reviewCategory() {
      when(critic1Agent.review("sid", "code")).thenReturn(TestTokenStream.of("c1"));
      when(critic2Agent.review("sid", "code")).thenReturn(TestTokenStream.of("c2"));
      String result = service.routeByCategory("review", "sid", "code");
      assertAll(() -> assertTrue(result.contains("c1")), () -> assertTrue(result.contains("c2")));
    }

    @Test
    @DisplayName("unknown category falls back to fastAgent")
    void unknownCategory() {
      when(fastAgent.chat("sid", "hello")).thenReturn("fast out");
      assertEquals("fast out", service.routeByCategory("other", "sid", "hello"));
    }

    @Test
    @DisplayName("vision category throws — text-only path cannot carry images")
    void visionCategoryThrows() {
      assertThrows(
          UnsupportedOperationException.class,
          () -> service.routeByCategory("vision", "sid", "describe this image"));
    }

    @Test
    @DisplayName("groq category calls GroqService directly when enabled")
    void groqCategoryDirect() {
      ClusterService svc = build(false, false, groqVerifier, "groq");
      when(groqVerifier.isEnabled()).thenReturn(true);
      when(groqVerifier.generate("hi", "sid")).thenReturn("groq direct answer");
      assertEquals("groq direct answer", svc.routeByCategory("groq", "sid", "hi"));
    }

    @Test
    @DisplayName("groq category throws when disabled")
    void groqCategoryThrowsWhenDisabled() {
      assertThrows(IllegalStateException.class, () -> service.routeByCategory("groq", "sid", "hi"));
    }

    @Test
    @DisplayName("gemini category calls GeminiCloudService directly when enabled")
    void geminiCategoryDirect() {
      when(geminiService.isEnabled()).thenReturn(true);
      when(geminiService.generate("hi", "sid")).thenReturn("gemini direct answer");
      assertEquals("gemini direct answer", service.routeByCategory("gemini", "sid", "hi"));
    }

    @Test
    @DisplayName("gemini category throws when disabled")
    void geminiCategoryThrowsWhenDisabled() {
      when(geminiService.isEnabled()).thenReturn(false);
      assertThrows(
          IllegalStateException.class, () -> service.routeByCategory("gemini", "sid", "hi"));
    }

    @Test
    @DisplayName("anthropic category calls AnthropicCloudService directly when enabled")
    void anthropicCategoryDirect() {
      when(anthropicCloudService.isEnabled()).thenReturn(true);
      when(anthropicCloudService.generate("hi", "sid")).thenReturn("anthropic direct answer");
      assertEquals("anthropic direct answer", service.routeByCategory("anthropic", "sid", "hi"));
    }

    @Test
    @DisplayName("anthropic category throws when disabled")
    void anthropicCategoryThrowsWhenDisabled() {
      when(anthropicCloudService.isEnabled()).thenReturn(false);
      assertThrows(
          IllegalStateException.class, () -> service.routeByCategory("anthropic", "sid", "hi"));
    }
  }

  // ── strongGenerate / brainiac provider switch ────────────────────────────

  @Nested
  @DisplayName("strongGenerate (brainiac provider switch)")
  class StrongGenerateProviderSwitch {

    @Test
    @DisplayName("provider=gemini uses GeminiCloudService when enabled")
    void geminiProviderUsesGemini() {
      ClusterService svc = build(false, false, null, "gemini");
      when(geminiService.isEnabled()).thenReturn(true);
      when(geminiService.generate("hi", "sid")).thenReturn("gemini brainiac answer");
      assertEquals("gemini brainiac answer", svc.routeByCategory("brainiac", "sid", "hi"));
    }

    @Test
    @DisplayName("provider=gemini falls back to local StrongAgent when disabled")
    void geminiProviderFallsBackWhenDisabled() {
      ClusterService svc = build(false, false, null, "gemini");
      when(geminiService.isEnabled()).thenReturn(false);
      when(strongAgent.chat(eq("sid"), eq("hi"), any())).thenReturn(strongResult("local answer"));
      assertEquals("local answer", svc.routeByCategory("brainiac", "sid", "hi"));
    }

    @Test
    @DisplayName("provider=gemini falls back to local StrongAgent when the call throws")
    void geminiProviderFallsBackOnException() {
      ClusterService svc = build(false, false, null, "gemini");
      when(geminiService.isEnabled()).thenReturn(true);
      when(geminiService.generate("hi", "sid")).thenThrow(new RuntimeException("gemini down"));
      when(strongAgent.chat(eq("sid"), eq("hi"), any()))
          .thenReturn(strongResult("local fallback answer"));
      assertEquals("local fallback answer", svc.routeByCategory("brainiac", "sid", "hi"));
    }

    @Test
    @DisplayName("provider=anthropic uses AnthropicCloudService when enabled")
    void anthropicProviderUsesAnthropic() {
      ClusterService svc = build(false, false, null, "anthropic");
      when(anthropicCloudService.isEnabled()).thenReturn(true);
      when(anthropicCloudService.generate("hi", "sid")).thenReturn("anthropic brainiac answer");
      assertEquals("anthropic brainiac answer", svc.routeByCategory("brainiac", "sid", "hi"));
    }

    @Test
    @DisplayName("provider=anthropic falls back to local StrongAgent when disabled")
    void anthropicProviderFallsBackWhenDisabled() {
      ClusterService svc = build(false, false, null, "anthropic");
      when(anthropicCloudService.isEnabled()).thenReturn(false);
      when(strongAgent.chat(eq("sid"), eq("hi"), any())).thenReturn(strongResult("local answer"));
      assertEquals("local answer", svc.routeByCategory("brainiac", "sid", "hi"));
    }

    @Test
    @DisplayName("provider=local always uses the local StrongAgent + verification pipeline")
    void localProviderUsesLocal() {
      ClusterService svc = build(false, false, null, "local");
      when(strongAgent.chat(eq("sid"), eq("hi"), any()))
          .thenReturn(strongResult("local only answer"));
      assertEquals("local only answer", svc.routeByCategory("brainiac", "sid", "hi"));
      verifyNoInteractions(geminiService, anthropicCloudService);
    }

    @Test
    @DisplayName("unrecognized provider value falls back to Groq behaviour (default case)")
    void unrecognizedProviderFallsBackToGroq() {
      ClusterService svc = build(false, false, groqVerifier, "made-up-provider");
      when(groqVerifier.isEnabled()).thenReturn(true);
      when(groqVerifier.generate("hi", "sid")).thenReturn("groq via default case");
      assertEquals("groq via default case", svc.routeByCategory("brainiac", "sid", "hi"));
    }

    @Test
    @DisplayName("null provider value defaults to groq")
    void nullProviderDefaultsToGroq() {
      ClusterService svc = build(false, false, groqVerifier, null);
      when(groqVerifier.isEnabled()).thenReturn(true);
      when(groqVerifier.generate("hi", "sid")).thenReturn("groq via null default");
      assertEquals("groq via null default", svc.routeByCategory("brainiac", "sid", "hi"));
    }

    @Test
    @DisplayName("provider=groq falls back to local when GroqService is non-null but disabled")
    void groqProviderFallsBackWhenNonNullDisabled() {
      ClusterService svc = build(false, false, groqVerifier, "groq");
      when(groqVerifier.isEnabled()).thenReturn(false);
      when(strongAgent.chat(eq("sid"), eq("hi"), any())).thenReturn(strongResult("local answer"));
      assertEquals("local answer", svc.routeByCategory("brainiac", "sid", "hi"));
    }

    @Test
    @DisplayName("provider=gemini falls back to local when GeminiCloudService bean is null")
    void geminiProviderFallsBackWhenServiceNull() {
      ClusterService svc = buildWithNullClouds("gemini");
      when(strongAgent.chat(eq("sid"), eq("hi"), any())).thenReturn(strongResult("local answer"));
      assertEquals("local answer", svc.routeByCategory("brainiac", "sid", "hi"));
    }

    @Test
    @DisplayName("provider=anthropic falls back to local when AnthropicCloudService bean is null")
    void anthropicProviderFallsBackWhenServiceNull() {
      ClusterService svc = buildWithNullClouds("anthropic");
      when(strongAgent.chat(eq("sid"), eq("hi"), any())).thenReturn(strongResult("local answer"));
      assertEquals("local answer", svc.routeByCategory("brainiac", "sid", "hi"));
    }

    private ClusterService buildWithNullClouds(String brainiacProvider) {
      return new ClusterService(
          plannerAgent,
          coderAgent,
          critic1Agent,
          critic2Agent,
          ragAgent,
          fastAgent,
          strongAgent,
          mcpTools,
          localConfig,
          protocolUtils,
          new ObjectMapper(),
          backendRegistry,
          proxyService,
          promptClassifier,
          null,
          null,
          null,
          false,
          false,
          brainiacProvider);
    }
  }

  // ── tryRawMultimodalPassthrough ──────────────────────────────────────────

  @Nested
  @DisplayName("tryRawMultimodalPassthrough")
  class TryRawMultimodalPassthrough {

    @Test
    @DisplayName("returns empty when modelHint is null")
    void nullModelHint() {
      assertTrue(
          service
              .tryRawMultimodalPassthrough(new ObjectMapper().createObjectNode(), null)
              .isEmpty());
    }

    @Test
    @DisplayName("returns empty when modelHint does not resolve to the vision role")
    void nonVisionModelHint() {
      assertTrue(
          service
              .tryRawMultimodalPassthrough(new ObjectMapper().createObjectNode(), "fast")
              .isEmpty());
    }

    @Test
    @DisplayName("returns empty when no healthy vision backend is configured")
    void noVisionBackend() {
      when(backendRegistry.findByRole("vision")).thenReturn(java.util.Optional.empty());
      assertTrue(
          service
              .tryRawMultimodalPassthrough(new ObjectMapper().createObjectNode(), "vision")
              .isEmpty());
    }

    @Test
    @DisplayName("forwards to the vision backend and returns its raw response")
    void forwardsToVisionBackend() {
      BackendEntry vision = ollamaBackend("vision1", "qwen2.5vl:7b", "vision");
      when(backendRegistry.findByRole("vision")).thenReturn(java.util.Optional.of(vision));
      ObjectNode requestBody = new ObjectMapper().createObjectNode();
      ObjectNode rawResponse =
          new ObjectMapper().createObjectNode().put("object", "chat.completion");
      when(proxyService.forwardRawOpenAi(requestBody, vision)).thenReturn(rawResponse);

      var result = service.tryRawMultimodalPassthrough(requestBody, "vision");

      assertTrue(result.isPresent());
      assertEquals(rawResponse, result.get());
    }
  }

  // ── context-aware tool detection ─────────────────────────────────────────

  @Nested
  @DisplayName("context-aware tool detection")
  class ContextAwareToolDetection {

    private ClusterService injectStore(SessionMemoryStore store) throws Exception {
      ClusterService svc = build(false, false, null, "groq");
      Field f = ClusterService.class.getDeclaredField("sessionMemoryStore");
      f.setAccessible(true);
      f.set(svc, store);
      return svc;
    }

    @Test
    @DisplayName("follow-up prompt matched via prior user turn in history")
    void contextMatchViaPriorUserTurn() throws Exception {
      SessionMemoryStore store = new SessionMemoryStore(30);
      store.updateMessages(
          "sess-ctx",
          List.of(
              UserMessage.from("what is the weather in new york?"),
              AiMessage.from("# Weather for New York...")));
      ClusterService svc = injectStore(store);

      // bare prompt has no weather keyword — only matches when combined with prior user turn
      when(mcpTools.findMcpTool("what about in Tampa?")).thenReturn(null);
      when(mcpTools.findMcpTool("what is the weather in new york?\nwhat about in Tampa?"))
          .thenReturn("get_weather_forecast");
      when(protocolUtils.buildToolArguments(any(), any(), eq("get_weather_forecast"), anyString()))
          .thenReturn(new ObjectMapper().createObjectNode().put("location", "Tampa"));
      ArrayNode toolResult = new ObjectMapper().createArrayNode();
      toolResult.addObject().put("type", "text").put("text", "Tampa weather data");
      when(mcpTools.dispatchToolCall(eq("get_weather_forecast"), any(), eq("sess-ctx")))
          .thenReturn(toolResult);
      when(protocolUtils.extractTextFromToolResult(any())).thenReturn("Tampa weather data");
      when(fastAgent.chat(eq("sess-ctx"), anyString())).thenReturn("It is sunny in Tampa.");

      String result = svc.routeByCategory("brainiac", "sess-ctx", "what about in Tampa?");
      assertEquals("It is sunny in Tampa.", result);
    }

    @Test
    @DisplayName("no context match when session store is null")
    void noContextMatchWhenStoreNull() {
      // service built without store — sessionMemoryStore is null
      when(mcpTools.findMcpTool("what about Tampa?")).thenReturn(null);
      when(fastAgent.chat("sess-none", "what about Tampa?")).thenReturn("No tool result.");

      String result = service.routeByCategory("fast", "sess-none", "what about Tampa?");
      assertEquals("No tool result.", result);
    }

    @Test
    @DisplayName("no context match when history is empty")
    void noContextMatchWhenHistoryEmpty() throws Exception {
      SessionMemoryStore store = new SessionMemoryStore(30);
      ClusterService svc = injectStore(store);
      when(mcpTools.findMcpTool("what about Tampa?")).thenReturn(null);
      when(fastAgent.chat("sess-empty", "what about Tampa?")).thenReturn("No match.");

      String result = svc.routeByCategory("fast", "sess-empty", "what about Tampa?");
      assertEquals("No match.", result);
    }
  }

  // ── parallelCriticReview ──────────────────────────────────────────────────

  @Nested
  @DisplayName("parallelCriticReview")
  class ParallelCriticReview {

    @Test
    @DisplayName("merges critic1 and critic2 outputs into markdown report")
    void mergesOutputs() {
      when(critic1Agent.review("sid", "code"))
          .thenReturn(TestTokenStream.of("correctness feedback"));
      when(critic2Agent.review("sid", "code")).thenReturn(TestTokenStream.of("design feedback"));
      String result = service.parallelCriticReview("sid", "code");
      assertAll(
          () -> assertTrue(result.contains("Critic 1")),
          () -> assertTrue(result.contains("correctness feedback")),
          () -> assertTrue(result.contains("Critic 2")),
          () -> assertTrue(result.contains("design feedback")));
    }
  }

  // ── accessors ─────────────────────────────────────────────────────────────

  @Nested
  @DisplayName("accessors")
  class Accessors {

    @Test
    @DisplayName("getShortAliases returns the static alias map")
    void getShortAliases() {
      Map<String, Role> aliases = service.getShortAliases();
      assertAll(
          () -> assertEquals(Role.PLAN, aliases.get("planner")),
          () -> assertEquals(Role.CODE, aliases.get("coder")),
          () -> assertEquals(Role.REVIEW, aliases.get("critic")),
          () -> assertEquals(Role.REVIEW, aliases.get("review")),
          () -> assertEquals(Role.RAG, aliases.get("rag")),
          () -> assertEquals(Role.RAG, aliases.get("documents")),
          () -> assertEquals(Role.FAST, aliases.get("fast")),
          () -> assertEquals(Role.AUTO, aliases.get("auto")));
    }

    @Test
    @DisplayName("findMcpTool delegates to mcpTools")
    void findMcpTool() {
      when(mcpTools.findMcpTool("generate image of a cat")).thenReturn("generate_image");
      assertEquals("generate_image", service.findMcpTool("generate image of a cat"));
    }

    @Test
    @DisplayName("getMcpServerName delegates to mcpTools")
    void getMcpServerName() {
      when(mcpTools.mcpServerName()).thenReturn("private-cluster");
      assertEquals("private-cluster", service.getMcpServerName());
    }

    @Test
    @DisplayName("getMcpTools returns the provider")
    void getMcpTools() {
      assertSame(mcpTools, service.getMcpTools());
    }

    @Test
    @DisplayName("getBackendRegistry returns the registry")
    void getBackendRegistry() {
      assertSame(backendRegistry, service.getBackendRegistry());
    }
  }

  // ── recordToMemory ────────────────────────────────────────────────────────

  @Nested
  @DisplayName("recordToMemory")
  class RecordToMemory {

    private ClusterService injectStore(SessionMemoryStore store) throws Exception {
      ClusterService svc = build(false, false, null, "groq");
      Field f = ClusterService.class.getDeclaredField("sessionMemoryStore");
      f.setAccessible(true);
      f.set(svc, store);
      return svc;
    }

    @Test
    @DisplayName("useClientHistory replaces the session's memory with the client's turns")
    void clientHistoryReplacesMemory() throws Exception {
      SessionMemoryStore store = new SessionMemoryStore(30);
      store.updateMessages("hist-1", List.of(UserMessage.from("stale question")));
      ClusterService svc = injectStore(store);
      svc.useClientHistory(
          "hist-1",
          List.of(new ChatTurn("user", "What is JPA?"), new ChatTurn("assistant", "An ORM spec.")));
      List<dev.langchain4j.data.message.ChatMessage> msgs = store.getMessages("hist-1");
      assertAll(
          () -> assertEquals(2, msgs.size()),
          () -> assertEquals("What is JPA?", ((UserMessage) msgs.get(0)).singleText()),
          () -> assertEquals("An ORM spec.", ((AiMessage) msgs.get(1)).text()));
    }

    @Test
    @DisplayName("useClientHistory keeps only the most recent messages")
    void clientHistoryTrimmed() throws Exception {
      SessionMemoryStore store = new SessionMemoryStore(30);
      ClusterService svc = injectStore(store);
      List<ChatTurn> turns = new ArrayList<>();
      for (int i = 0; i < ClusterService.CLIENT_HISTORY_LIMIT + 4; i++) {
        turns.add(new ChatTurn(i % 2 == 0 ? "user" : "assistant", "turn " + i));
      }
      svc.useClientHistory("hist-2", turns);
      List<dev.langchain4j.data.message.ChatMessage> msgs = store.getMessages("hist-2");
      assertAll(
          () -> assertEquals(ClusterService.CLIENT_HISTORY_LIMIT, msgs.size()),
          () -> assertEquals("turn 4", ((UserMessage) msgs.get(0)).singleText()));
    }

    @Test
    @DisplayName("useClientHistory is a no-op without a store, session or turns")
    void clientHistoryNoOps() throws Exception {
      SessionMemoryStore store = new SessionMemoryStore(30);
      ClusterService svc = injectStore(store);
      List<ChatTurn> one = List.of(new ChatTurn("user", "hi"));
      assertAll(
          () -> assertDoesNotThrow(() -> service.useClientHistory("hist-3", one)),
          () -> assertDoesNotThrow(() -> svc.useClientHistory(null, one)),
          () -> assertDoesNotThrow(() -> svc.useClientHistory("hist-3", null)),
          () -> assertDoesNotThrow(() -> svc.useClientHistory("hist-3", List.of())));
      assertEquals(0, store.activeSessionCount());
    }

    @Test
    @DisplayName("a follow-up web search searches with the previous question")
    void followUpWebSearchUsesPreviousQuestion() throws Exception {
      SessionMemoryStore store = new SessionMemoryStore(30);
      ClusterService svc = injectStore(store);
      svc.useClientHistory(
          "hist-ws",
          List.of(
              new ChatTurn("user", "What is the Kessel Run?"),
              new ChatTurn("assistant", "A hyperspace route.")));
      String prompt = "Who is famous for completing it?";
      String joined = "What is the Kessel Run?\n" + prompt;
      ObjectNode args = new ObjectMapper().createObjectNode();
      ArrayNode toolResult = new ObjectMapper().createArrayNode();
      when(mcpTools.findMcpTool(prompt)).thenReturn("web_search");
      when(protocolUtils.buildToolArguments(any(), eq(mcpTools), eq("web_search"), eq(joined)))
          .thenReturn(args);
      when(mcpTools.dispatchToolCall("web_search", args, "hist-ws")).thenReturn(toolResult);
      when(protocolUtils.extractTextFromToolResult(toolResult)).thenReturn("Han Solo");
      when(fastAgent.chat(eq("hist-ws"), contains("Han Solo"))).thenReturn("Han Solo did.");

      assertEquals("Han Solo did.", svc.routeByCategory("fast", "hist-ws", prompt));
    }

    @Test
    @DisplayName("writes user+assistant messages into session store")
    void writesMessagesToStore() throws Exception {
      SessionMemoryStore store = new SessionMemoryStore(30);
      ClusterService svc = injectStore(store);
      svc.recordToMemory("what is the weather?", "It is sunny.", "rec-1");
      List<dev.langchain4j.data.message.ChatMessage> msgs = store.getMessages("rec-1");
      assertEquals(2, msgs.size());
      assertEquals("what is the weather?", ((UserMessage) msgs.get(0)).singleText());
      assertEquals("It is sunny.", ((AiMessage) msgs.get(1)).text());
    }

    @Test
    @DisplayName("no-op when sessionMemoryStore is null")
    void noOpWhenStoreNull() {
      // service built without store injection — must not throw
      assertDoesNotThrow(() -> service.recordToMemory("q", "a", "rec-2"));
    }

    @Test
    @DisplayName("no-op when sessionId is null")
    void noOpWhenSessionIdNull() throws Exception {
      SessionMemoryStore store = new SessionMemoryStore(30);
      ClusterService svc = injectStore(store);
      assertDoesNotThrow(() -> svc.recordToMemory("q", "a", null));
      assertEquals(0, store.activeSessionCount());
    }
  }

  // ── Brainiac: continuations, grounded answers, streaming ──────────────────

  @Nested
  @DisplayName("brainiac follow-ups, grounding and streaming")
  class Brainiac {

    private final List<String> pieces = new ArrayList<>();
    private static final String PREVIOUS = "Summariize his main JPA course";
    private static final String PROMPT = "Provide me a more detailed contents of the course";
    private static final String JOINED = PREVIOUS + "\n" + PROMPT;
    private static final String EXCHANGE = PREVIOUS + "\nLearn Spring Data JPA\n" + PROMPT;

    private ClusterService withHistory(ClusterService svc) throws Exception {
      Field f = ClusterService.class.getDeclaredField("sessionMemoryStore");
      f.setAccessible(true);
      f.set(svc, new SessionMemoryStore(30));
      Field p = ClusterService.class.getDeclaredField("ragProbe");
      p.setAccessible(true);
      p.set(svc, ragProbe);
      svc.useClientHistory(
          "sess-c",
          List.of(
              new ChatTurn("user", PREVIOUS), new ChatTurn("assistant", "Learn Spring Data JPA")));
      return svc;
    }

    private Content chunk() {
      return Content.from(dev.langchain4j.data.segment.TextSegment.from("6 modules, 36 lessons"));
    }

    private ToolExecution tool(boolean failed) {
      ToolExecution t = mock(ToolExecution.class);
      when(t.hasFailed()).thenReturn(failed);
      return t;
    }

    @Test
    @DisplayName("a signal-less continuation is probed with the previous question → rag")
    void continuationGoesToRag() throws Exception {
      ClusterService svc = withHistory(build(false, false, null, "local"));
      when(promptClassifier.isFallback(PROMPT)).thenReturn(true);
      when(promptClassifier.classify(JOINED)).thenReturn("brainiac");
      when(promptClassifier.isFallback(JOINED)).thenReturn(true);
      when(ragProbe.hasRelevantDocuments(EXCHANGE)).thenReturn(true);

      assertEquals("rag", svc.resolveStreamingCategory("auto", PROMPT, "sess-c"));
    }

    @Test
    @DisplayName("a continuation the knowledge base doesn't cover stays on brainiac")
    void continuationProbeMissStaysBrainiac() throws Exception {
      ClusterService svc = withHistory(build(false, false, null, "local"));
      when(promptClassifier.isFallback(PROMPT)).thenReturn(true);
      when(promptClassifier.classify(JOINED)).thenReturn("brainiac");
      when(promptClassifier.isFallback(JOINED)).thenReturn(true);

      assertEquals("brainiac", svc.resolveStreamingCategory("auto", PROMPT, "sess-c"));
    }

    @Test
    @DisplayName("a joined prompt with a real brainiac signal is not probed")
    void joinedSignalNotProbed() throws Exception {
      ClusterService svc = withHistory(build(false, false, null, "local"));
      when(promptClassifier.isFallback(PROMPT)).thenReturn(true);
      when(promptClassifier.classify(JOINED)).thenReturn("brainiac");

      assertEquals("brainiac", svc.resolveStreamingCategory("auto", PROMPT, "sess-c"));
      verify(ragProbe, never()).hasRelevantDocuments(anyString());
    }

    @Test
    @DisplayName("RAG and StrongAgent search with the joined text for a continuation")
    void agentsSearchWithJoinedText() throws Exception {
      ClusterService svc = withHistory(build(false, false, null, "local"));
      when(promptClassifier.isFallback(PROMPT)).thenReturn(true);
      when(ragAgent.answer(eq("sess-c"), eq(PROMPT), any())).thenReturn("rag answer");
      when(strongAgent.chat(eq("sess-c"), eq(PROMPT), any())).thenReturn(strongResult("strong"));

      svc.routeByCategory("rag", "sess-c", PROMPT);
      svc.routeByCategory("brainiac", "sess-c", PROMPT);

      verify(ragAgent)
          .answer(
              eq("sess-c"), eq(PROMPT), argThat(p -> EXCHANGE.equals(p.get(FollowUp.SEARCH_TEXT))));
      verify(strongAgent)
          .chat(
              eq("sess-c"), eq(PROMPT), argThat(p -> EXCHANGE.equals(p.get(FollowUp.SEARCH_TEXT))));
    }

    @Test
    @DisplayName("a source question is searched by its topic")
    void sourceQuestionSearchedByTopic() {
      String q = "How does Memory Alpha describe the Borg Queen?";
      when(ragAgent.answer(eq("sid"), eq(q), any())).thenReturn("x");
      service.routeByCategory("rag", "sid", q);
      verify(ragAgent)
          .answer(
              eq("sid"), eq(q), argThat(p -> "the Borg Queen".equals(p.get(FollowUp.SEARCH_TEXT))));
    }

    @Test
    @DisplayName("an empty client history (a new conversation) clears the session")
    void emptyHistoryClearsSession() throws Exception {
      ClusterService svc = withHistory(build(false, false, null, "local"));
      svc.useClientHistory("sess-c", List.of());
      Field f = ClusterService.class.getDeclaredField("sessionMemoryStore");
      f.setAccessible(true);
      assertTrue(((SessionMemoryStore) f.get(svc)).getMessages("sess-c").isEmpty());
    }

    @Test
    @DisplayName("a prompt that is not a continuation carries no search text")
    void noSearchTextForFreshPrompt() {
      when(ragAgent.answer(eq("sid"), eq("What is IDIC?"), any())).thenReturn("x");
      service.routeByCategory("rag", "sid", "What is IDIC?");
      verify(ragAgent)
          .answer(
              eq("sid"), eq("What is IDIC?"), argThat(p -> !p.containsKey(FollowUp.SEARCH_TEXT)));
    }

    @Test
    @DisplayName("an answer grounded in retrieved chunks skips verification")
    void groundedInChunksSkipsVerification() {
      ClusterService svc = build(false, true, null, "local");
      when(strongAgent.chat(eq("g"), eq("q"), any()))
          .thenReturn(
              Result.<String>builder()
                  .content("grounded")
                  .sources(List.of(chunk()))
                  .toolExecutions(List.of())
                  .build());

      assertEquals("grounded", svc.routeByCategory("brainiac", "g", "q"));
      verifyNoInteractions(critic1Agent);
    }

    @Test
    @DisplayName("an answer built on a successful tool call skips verification")
    void groundedInToolSkipsVerification() {
      ClusterService svc = build(false, true, null, "local");
      ToolExecution ok = tool(false);
      when(strongAgent.chat(eq("g"), eq("q"), any()))
          .thenReturn(
              Result.<String>builder()
                  .content("from the page")
                  .sources(null)
                  .toolExecutions(List.of(ok))
                  .build());

      assertEquals("from the page", svc.routeByCategory("brainiac", "g", "q"));
      verifyNoInteractions(critic1Agent);
    }

    @Test
    @DisplayName("only failed tool calls still get verified")
    void failedToolsStillVerified() {
      ClusterService svc = build(false, true, null, "local");
      ToolExecution failed = tool(true);
      when(strongAgent.chat(eq("g"), eq("q"), any()))
          .thenReturn(
              Result.<String>builder()
                  .content("guess")
                  .sources(List.of())
                  .toolExecutions(List.of(failed))
                  .build());
      when(critic1Agent.verify(eq("g:verify"), anyString())).thenReturn("VERIFIED");

      assertEquals("guess", svc.routeByCategory("brainiac", "g", "q"));
      verify(critic1Agent).verify(eq("g:verify"), anyString());
    }

    @Test
    @DisplayName("local brainiac streams each piece; a grounded answer gets no verification")
    void streamsGroundedAnswer() {
      ClusterService svc = build(false, true, null, "local");
      when(strongAgent.chatStream(eq("st"), eq("q"), any()))
          .thenReturn(TestTokenStream.grounded(List.of(chunk()), List.of(), "Six ", "modules."));

      svc.streamByCategory("brainiac", "st", "q", pieces::add);

      assertEquals(List.of("Six ", "modules."), pieces);
      verifyNoInteractions(critic1Agent);
    }

    @Test
    @DisplayName("an ungrounded streamed answer gets flagged claims appended as a note")
    void streamedFlagsAppended() {
      ClusterService svc = build(false, true, null, "local");
      ToolExecution failed = tool(true);
      when(strongAgent.chatStream(eq("st"), eq("q"), any()))
          .thenReturn(TestTokenStream.grounded(List.of(), List.of(failed), "Answer."));
      when(critic1Agent.verify(eq("st:verify"), contains("Answer."))).thenReturn("Date is wrong.");

      svc.streamByCategory("brainiac", "st", "q", pieces::add);

      assertAll(
          () -> assertEquals("Answer.", pieces.get(0)),
          () -> assertTrue(pieces.get(1).contains("Verification notes:** Date is wrong.")),
          () -> verify(critic1Agent, never()).correct(anyString(), anyString()));
    }

    @Test
    @DisplayName("a verified, failed or disabled check adds no note to a streamed answer")
    void streamedNoNote() {
      ClusterService verified = build(false, true, null, "local");
      when(strongAgent.chatStream(anyString(), eq("q"), any()))
          .thenAnswer(inv -> TestTokenStream.of("Answer."));
      when(critic1Agent.verify(eq("a:verify"), anyString())).thenReturn("VERIFIED");
      when(critic1Agent.verify(eq("b:verify"), anyString())).thenThrow(new RuntimeException("x"));

      verified.streamByCategory("brainiac", "a", "q", pieces::add);
      verified.streamByCategory("brainiac", "b", "q", pieces::add);
      build(false, false, null, "local").streamByCategory("brainiac", "c", "q", pieces::add);

      assertEquals(List.of("Answer.", "Answer.", "Answer."), pieces);
    }

    @Test
    @DisplayName("Groq verifies streamed answers when it is enabled")
    void streamedGroqVerifier() {
      GroqService groq = mock(GroqService.class);
      when(groq.isEnabled()).thenReturn(true);
      when(groq.verify(anyString())).thenReturn("Check the year.");
      when(strongAgent.chatStream(eq("gq"), eq("q"), any())).thenReturn(TestTokenStream.of("A."));

      build(false, true, groq, "local").streamByCategory("brainiac", "gq", "q", pieces::add);

      assertTrue(pieces.get(1).contains("Check the year."));
    }

    @Test
    @DisplayName("a streamed brainiac failure surfaces as IllegalStateException")
    void streamedFailure() {
      ClusterService svc = build(false, false, null, "local");
      when(strongAgent.chatStream(eq("f"), eq("q"), any()))
          .thenReturn(TestTokenStream.failing(new RuntimeException("ollama down")));

      IllegalStateException e =
          assertThrows(
              IllegalStateException.class,
              () -> svc.streamByCategory("brainiac", "f", "q", pieces::add));
      assertTrue(e.getMessage().contains("brainiac answer failed"));
    }

    @Test
    @DisplayName("brainiac on a cloud provider is not streamed")
    void cloudBrainiacNotStreamed() {
      when(strongAgent.chat(eq("cl"), eq("q"), any())).thenReturn(strongResult("whole"));

      service.streamByCategory("brainiac", "cl", "q", pieces::add);

      assertEquals(List.of("whole"), pieces);
      verify(strongAgent, never()).chatStream(anyString(), anyString(), any());
    }
  }

  // ── dispatch: MCP tool path ───────────────────────────────────────────────

  @Nested
  @DisplayName("dispatch MCP tool path")
  class DispatchMcpTool {

    @Test
    @DisplayName("tool result is narrated through FastAgent")
    void narratesToolResult() throws Exception {
      ObjectNode args = new ObjectMapper().createObjectNode();
      ArrayNode toolResult = new ObjectMapper().createArrayNode();
      when(mcpTools.findMcpTool("what is the weather")).thenReturn("get_weather_forecast");
      when(protocolUtils.buildToolArguments(any(), eq(mcpTools), eq("get_weather_forecast"), any()))
          .thenReturn(args);
      when(mcpTools.dispatchToolCall(eq("get_weather_forecast"), eq(args), eq("sess-tool")))
          .thenReturn(toolResult);
      when(protocolUtils.extractTextFromToolResult(toolResult)).thenReturn("Sunny, 25C");
      when(fastAgent.chat(eq("sess-tool"), contains("Sunny, 25C"))).thenReturn("It is sunny.");

      String result = service.dispatch("what is the weather", "auto", "sess-tool");
      assertEquals("It is sunny.", result);
      verify(fastAgent).chat(eq("sess-tool"), contains("Question: what is the weather"));
    }

    @Test
    @DisplayName(
        "image-generation tool result renders inline via a Markdown image tag plus a download link")
    void imageToolResultReturnsUrl() throws Exception {
      ObjectNode args = new ObjectMapper().createObjectNode();
      ArrayNode toolResult = new ObjectMapper().createArrayNode();
      when(mcpTools.findMcpTool(anyString())).thenReturn("generate_image");
      when(protocolUtils.buildToolArguments(any(), any(), any(), any())).thenReturn(args);
      when(mcpTools.dispatchToolCall(any(), any(), any())).thenReturn(toolResult);
      when(protocolUtils.extractTextFromToolResult(toolResult))
          .thenReturn("Image generated successfully\nURL: http://host/img.png");

      String result = service.dispatch("draw a cat", "auto", "sess-img");
      assertAll(
          () -> assertTrue(result.contains("![Generated image](http://host/img.png)")),
          () -> assertTrue(result.contains("Download: http://host/img.png")),
          () -> assertFalse(result.contains("Image generated successfully")),
          () -> assertFalse(result.contains("View it at")),
          () -> verifyNoInteractions(fastAgent));
    }

    @Test
    @DisplayName("image tool result without URL line returns raw tool text")
    void imageToolResultWithoutUrl() throws Exception {
      ObjectNode args = new ObjectMapper().createObjectNode();
      ArrayNode toolResult = new ObjectMapper().createArrayNode();
      when(mcpTools.findMcpTool(anyString())).thenReturn("generate_image");
      when(protocolUtils.buildToolArguments(any(), any(), any(), any())).thenReturn(args);
      when(mcpTools.dispatchToolCall(any(), any(), any())).thenReturn(toolResult);
      when(protocolUtils.extractTextFromToolResult(toolResult))
          .thenReturn("Image generated successfully (no url here)");

      String result = service.dispatch("draw a dog", "auto", "sess-img2");
      assertEquals("Image generated successfully (no url here)", result);
    }

    @Test
    @DisplayName("scorer session skips MCP tool detection")
    void scorerSessionSkipsTool() {
      when(promptClassifier.classify(anyString())).thenReturn("fast");
      when(fastAgent.chat(anyString(), anyString())).thenReturn("scored");
      // ":scorer" suffix → findMcpTool must NOT be consulted.
      String result = service.dispatch("rate this 1-10", "auto", "sess-1:scorer");
      assertAll(
          () -> assertEquals("scored", result),
          () -> verify(mcpTools, never()).findMcpTool(anyString()));
    }

    @Test
    @DisplayName("tool dispatch failure falls through to normal routing")
    void toolFailureFallsThrough() throws Exception {
      ObjectNode args = new ObjectMapper().createObjectNode();
      when(mcpTools.findMcpTool(anyString())).thenReturn("get_weather_forecast");
      when(protocolUtils.buildToolArguments(any(), any(), any(), any())).thenReturn(args);
      when(mcpTools.dispatchToolCall(any(), any(), any()))
          .thenThrow(new RuntimeException("tool boom"));
      when(promptClassifier.classify(anyString())).thenReturn("fast");
      when(fastAgent.chat(anyString(), anyString())).thenReturn("recovered");

      String result = service.dispatch("weather please", "auto", "sess-fail");
      assertEquals("recovered", result);
    }
  }

  // ── MCP tool confirmation flow ────────────────────────────────────────────

  @Nested
  @DisplayName("MCP tool confirmation flow")
  class ConfirmationFlow {

    private ClusterService injectPendingStore(PendingToolCallStore store) throws Exception {
      ClusterService svc = build(false, false, null, "groq");
      Field f = ClusterService.class.getDeclaredField("pendingToolCallStore");
      f.setAccessible(true);
      f.set(svc, store);
      return svc;
    }

    private ClusterToolDefinition confirmRequiredTool(String name) {
      return new ClusterToolDefinition(
          name,
          "desc",
          List.of(),
          p -> true,
          (args, key) -> null,
          false,
          ToolMode.MCP,
          "github",
          true);
    }

    @Test
    @DisplayName(
        "tool flagged requiresConfirmation is held, not executed, and asks for confirmation")
    void holdsConfirmationRequiredTool() throws Exception {
      ClusterService svc = injectPendingStore(new PendingToolCallStore(10));
      ObjectNode args = new ObjectMapper().createObjectNode().put("body", "nice PR!");
      when(mcpTools.findMcpTool(anyString())).thenReturn("add_comment_to_pending_review");
      when(mcpTools.toolDefinitions())
          .thenReturn(List.of(confirmRequiredTool("add_comment_to_pending_review")));
      when(protocolUtils.buildToolArguments(
              any(), any(), eq("add_comment_to_pending_review"), any()))
          .thenReturn(args);

      String result = svc.dispatch("please comment on the PR", "auto", "sess-confirm");

      assertAll(
          () -> assertTrue(result.contains("add_comment_to_pending_review")),
          () -> assertTrue(result.toLowerCase().contains("yes")),
          () -> verify(mcpTools, never()).dispatchToolCall(any(), any(), any()));
    }

    @Test
    @DisplayName("affirmative reply in the next turn executes the held tool with the original args")
    void affirmativeReplyExecutesHeldTool() throws Exception {
      PendingToolCallStore store = new PendingToolCallStore(10);
      ClusterService svc = injectPendingStore(store);
      ObjectNode args = new ObjectMapper().createObjectNode().put("body", "nice PR!");
      store.put("sess-confirm2", "add_comment_to_pending_review", args);

      ArrayNode toolResult = new ObjectMapper().createArrayNode();
      when(mcpTools.dispatchToolCall("add_comment_to_pending_review", args, "sess-confirm2"))
          .thenReturn(toolResult);
      when(protocolUtils.extractTextFromToolResult(toolResult)).thenReturn("Comment posted.");
      when(fastAgent.chat(eq("sess-confirm2"), contains("Comment posted."))).thenReturn("Done!");

      String result = svc.dispatch("yes", "auto", "sess-confirm2");

      assertAll(
          () -> assertEquals("Done!", result),
          () -> assertTrue(store.consume("sess-confirm2").isEmpty()));
    }

    @Test
    @DisplayName("non-affirmative reply cancels the held tool and falls through to normal routing")
    void nonAffirmativeReplyCancels() throws Exception {
      PendingToolCallStore store = new PendingToolCallStore(10);
      ClusterService svc = injectPendingStore(store);
      store.put(
          "sess-confirm3", "add_comment_to_pending_review", new ObjectMapper().createObjectNode());
      when(mcpTools.findMcpTool(anyString())).thenReturn(null);
      when(promptClassifier.classify(anyString())).thenReturn("fast");
      when(fastAgent.chat(eq("sess-confirm3"), eq("actually never mind"))).thenReturn("OK.");

      String result = svc.dispatch("actually never mind", "auto", "sess-confirm3");

      assertAll(
          () -> assertEquals("OK.", result),
          () -> verify(mcpTools, never()).dispatchToolCall(any(), any(), any()),
          () -> assertTrue(store.consume("sess-confirm3").isEmpty()));
    }

    @Test
    @DisplayName("missing required arguments returns a clarifying message instead of dispatching")
    void missingArgumentsReturnsClarification() {
      when(mcpTools.findMcpTool(anyString())).thenReturn("add_comment_to_pending_review");
      when(protocolUtils.buildToolArguments(
              any(), any(), eq("add_comment_to_pending_review"), any()))
          .thenThrow(
              new MissingToolArgumentsException(
                  "add_comment_to_pending_review", List.of("owner", "repo")));

      String result = service.dispatch("comment on the PR", "auto", "sess-missing");

      assertAll(
          () -> assertTrue(result.contains("owner")),
          () -> assertTrue(result.contains("repo")),
          () -> verifyNoInteractions(fastAgent));
    }

    @Test
    @DisplayName("confirmation-required tool still returns a prompt when no store is wired")
    void confirmationWorksWithoutStoreWired() {
      // `service` (built in the outer @BeforeEach) never had pendingToolCallStore injected.
      ObjectNode args = new ObjectMapper().createObjectNode();
      when(mcpTools.findMcpTool(anyString())).thenReturn("add_comment_to_pending_review");
      when(mcpTools.toolDefinitions())
          .thenReturn(List.of(confirmRequiredTool("add_comment_to_pending_review")));
      when(protocolUtils.buildToolArguments(
              any(), any(), eq("add_comment_to_pending_review"), any()))
          .thenReturn(args);

      String result = service.dispatch("comment on the PR", "auto", "sess-nostore");

      assertTrue(result.contains("add_comment_to_pending_review"));
    }
  }

  // ── dispatch: backend registry path ───────────────────────────────────────

  @Nested
  @DisplayName("dispatch backend registry path")
  class DispatchBackend {

    @BeforeEach
    void noTool() {
      when(mcpTools.findMcpTool(anyString())).thenReturn(null);
    }

    @Test
    @DisplayName("primary Ollama model routes through the backend's specialist agent")
    void ollamaPrimaryModelUsesAgent() {
      BackendEntry backend = ollamaBackend("coder-node", "qwen2.5-coder:7b", "code");
      when(backendRegistry.resolve("qwen2.5-coder:7b")).thenReturn(List.of(backend));
      when(coderAgent.code("sess-b1", "build it")).thenReturn(TestTokenStream.of("agent code out"));

      String result = service.dispatch("build it", "qwen2.5-coder:7b", "sess-b1");
      assertAll(
          () -> assertEquals("agent code out", result),
          () -> verify(coderAgent).code("sess-b1", "build it"),
          () -> verifyNoInteractions(proxyService));
    }

    @Test
    @DisplayName("secondary Ollama model forwards via ProxyService")
    void ollamaSecondaryModelForwards() {
      BackendEntry backend = ollamaBackend("img-node", "qwen2.5:7b", "fast");
      when(backendRegistry.resolve("x/flux2-klein:4b")).thenReturn(List.of(backend));
      when(proxyService.forward(eq("make art"), eq(backend), eq("x/flux2-klein:4b"), eq("sess-b2")))
          .thenReturn("proxied");

      String result = service.dispatch("make art", "x/flux2-klein:4b", "sess-b2");
      assertEquals("proxied", result);
    }

    @Test
    @DisplayName("cloud backend forwards via ProxyService")
    void cloudBackendForwards() {
      BackendEntry backend = cloudBackend("groq", BackendType.OPENAI);
      when(backendRegistry.resolve("cloud-model")).thenReturn(List.of(backend));
      when(proxyService.forward(eq("hi"), eq(backend), eq("cloud-model"), eq("sess-b3")))
          .thenReturn("cloud reply");

      String result = service.dispatch("hi", "cloud-model", "sess-b3");
      assertEquals("cloud reply", result);
    }

    @Test
    @DisplayName("failed backend is marked unhealthy and the next candidate is tried")
    void failoverToNextBackend() {
      BackendEntry bad = cloudBackend("bad", BackendType.OPENAI);
      BackendEntry good = cloudBackend("good", BackendType.OPENAI);
      when(backendRegistry.resolve("cloud-model")).thenReturn(List.of(bad, good));
      when(proxyService.forward(any(), eq(bad), any(), any()))
          .thenThrow(new RuntimeException("network error"));
      when(proxyService.forward(any(), eq(good), any(), any())).thenReturn("second backend ok");

      String result = service.dispatch("hi", "cloud-model", "sess-b4");
      assertAll(
          () -> assertEquals("second backend ok", result),
          () -> verify(backendRegistry).markUnhealthy("bad"));
    }

    @Test
    @DisplayName("all backends failing falls back to FastAgent")
    void allBackendsFailFallbackFast() {
      BackendEntry bad = cloudBackend("bad", BackendType.OPENAI);
      when(backendRegistry.resolve("cloud-model")).thenReturn(List.of(bad));
      when(proxyService.forward(any(), any(), any(), any()))
          .thenThrow(new RuntimeException("down"));
      when(localConfig.getDefaultModelName()).thenReturn("qwen2.5:7b");
      when(fastAgent.chat(eq("sess-b5"), eq("hi"))).thenReturn("fast fallback");

      String result = service.dispatch("hi", "cloud-model", "sess-b5");
      assertAll(
          () -> assertEquals("fast fallback", result),
          () -> verify(backendRegistry).markUnhealthy("bad"));
    }

    @Test
    @DisplayName("image-only model error appends an explanatory note to the FastAgent reply")
    void imageOnlyErrorAppendsNote() {
      BackendEntry backend = ollamaBackend("img", "qwen2.5:7b", "fast");
      when(backendRegistry.resolve("flux-image")).thenReturn(List.of(backend));
      // modelHint != defaultModel → forwards via proxy, which raises the image-only error.
      when(proxyService.forward(any(), eq(backend), eq("flux-image"), any()))
          .thenThrow(new RuntimeException("model flux-image does not support chat"));
      when(localConfig.getDefaultModelName()).thenReturn("qwen2.5:7b");
      when(fastAgent.chat(eq("sess-b6"), eq("hello"))).thenReturn("here is a chat reply");

      String result = service.dispatch("hello", "flux-image", "sess-b6");
      assertAll(
          () -> assertTrue(result.contains("here is a chat reply")),
          () -> assertTrue(result.contains("image-generation model")),
          () -> verify(backendRegistry, never()).markUnhealthy(anyString()));
    }

    @Test
    @DisplayName("backend failure with null exception message is treated as a normal failure")
    void nullMessageExceptionNotImageOnly() {
      BackendEntry backend = cloudBackend("nullmsg", BackendType.OPENAI);
      when(backendRegistry.resolve("cloud-model")).thenReturn(List.of(backend));
      // Exception with a null message → isImageOnlyError must return false (msg == null branch).
      when(proxyService.forward(any(), any(), any(), any()))
          .thenThrow(new RuntimeException((String) null));
      when(localConfig.getDefaultModelName()).thenReturn("qwen2.5:7b");
      when(fastAgent.chat(eq("sess-bn"), eq("hi"))).thenReturn("fast after null err");

      String result = service.dispatch("hi", "cloud-model", "sess-bn");
      assertAll(
          () -> assertEquals("fast after null err", result),
          () -> verify(backendRegistry).markUnhealthy("nullmsg"));
    }

    @Test
    @DisplayName("empty candidate list routes to FastAgent")
    void emptyCandidatesFastAgent() {
      when(backendRegistry.resolve("unknown")).thenReturn(List.of());
      when(localConfig.getDefaultModelName()).thenReturn("qwen2.5:7b");
      when(fastAgent.chat(eq("sess-b7"), eq("hi"))).thenReturn("default fast");

      String result = service.dispatch("hi", "unknown", "sess-b7");
      assertEquals("default fast", result);
    }
  }

  // ── dispatchToFastOrStrong (auto-upgrade) ─────────────────────────────────

  @Nested
  @DisplayName("dispatch auto-upgrade path")
  class AutoUpgrade {

    @BeforeEach
    void noTool() {
      when(mcpTools.findMcpTool(anyString())).thenReturn(null);
    }

    @Test
    @DisplayName("classifier 'strong' upgrades a no-hint request to StrongAgent")
    void upgradesToStrong() {
      ClusterService svc = autoUpgradeService();
      when(promptClassifier.classify("complex prompt")).thenReturn("brainiac");
      when(strongAgent.chat(eq("sess-au1"), eq("complex prompt"), any()))
          .thenReturn(strongResult("strong reply"));

      String result = svc.dispatch("complex prompt", null, "sess-au1");
      assertAll(
          () -> assertEquals("strong reply", result),
          () -> verify(strongAgent).chat(eq("sess-au1"), eq("complex prompt"), any()),
          () -> verifyNoInteractions(fastAgent));
    }

    @Test
    @DisplayName("classifier specialist category is honoured (code)")
    void upgradesToSpecialist() {
      ClusterService svc = autoUpgradeService();
      when(promptClassifier.classify("write a function")).thenReturn("code");
      when(coderAgent.code("sess-au2", "write a function"))
          .thenReturn(TestTokenStream.of("code out"));

      String result = svc.dispatch("write a function", null, "sess-au2");
      assertAll(
          () -> assertEquals("code out", result),
          () -> verify(coderAgent).code("sess-au2", "write a function"));
    }

    @Test
    @DisplayName("classifier 'fast' stays on FastAgent")
    void staysFast() {
      ClusterService svc = autoUpgradeService();
      when(promptClassifier.classify("hello there")).thenReturn("fast");
      when(localConfig.getDefaultModelName()).thenReturn("qwen2.5:7b");
      when(fastAgent.chat("sess-au3", "hello there")).thenReturn("fast reply");

      String result = svc.dispatch("hello there", null, "sess-au3");
      assertAll(
          () -> assertEquals("fast reply", result),
          () -> verify(fastAgent).chat("sess-au3", "hello there"),
          () -> verifyNoInteractions(strongAgent));
    }
  }

  // ── auto: classifier "probe" → RagProbe ──────────────────────────────────

  @Nested
  @DisplayName("auto probe (factual questions)")
  class AutoProbe {

    @BeforeEach
    void noTool() {
      when(mcpTools.findMcpTool(anyString())).thenReturn(null);
    }

    @Test
    @DisplayName("probe with a knowledge-base match routes auto to RagAgent")
    void probeMatchGoesToRag() throws Exception {
      ClusterService svc = probeService();
      when(promptClassifier.classify("What is IDIC?")).thenReturn("probe");
      when(ragProbe.hasRelevantDocuments("What is IDIC?")).thenReturn(true);
      when(ragAgent.answer(eq("sess-p1"), eq("What is IDIC?"), any())).thenReturn("rag reply");

      assertAll(
          () -> assertEquals("rag reply", svc.dispatch("What is IDIC?", "auto", "sess-p1")),
          () -> verifyNoInteractions(fastAgent));
    }

    @Test
    @DisplayName("probe without a match routes auto to FastAgent")
    void probeMissGoesToFast() throws Exception {
      ClusterService svc = probeService();
      when(promptClassifier.classify("How do I boil an egg?")).thenReturn("probe");
      when(ragProbe.hasRelevantDocuments("How do I boil an egg?")).thenReturn(false);
      when(fastAgent.chat("sess-p2", "How do I boil an egg?")).thenReturn("fast reply");

      assertAll(
          () ->
              assertEquals("fast reply", svc.dispatch("How do I boil an egg?", "auto", "sess-p2")),
          () -> verifyNoInteractions(ragAgent));
    }

    @Test
    @DisplayName("probe on the no-hint auto-upgrade path routes to RagAgent on a match")
    void probeOnDefaultPath() throws Exception {
      ClusterService svc = probeService();
      when(promptClassifier.classify("Who was Surak?")).thenReturn("probe");
      when(ragProbe.hasRelevantDocuments("Who was Surak?")).thenReturn(true);
      when(ragAgent.answer(eq("sess-p3"), eq("Who was Surak?"), any())).thenReturn("rag reply");

      assertEquals("rag reply", svc.dispatch("Who was Surak?", null, "sess-p3"));
    }

    @Test
    @DisplayName("without a RagProbe bean, probe falls back to FastAgent")
    void noProbeBeanMeansFast() {
      ClusterService svc = autoUpgradeService();
      when(promptClassifier.classify("What is IDIC?")).thenReturn("probe");
      when(fastAgent.chat("sess-p4", "What is IDIC?")).thenReturn("fast reply");

      assertEquals("fast reply", svc.dispatch("What is IDIC?", "auto", "sess-p4"));
    }
  }

  // ── routeByCategory: strong arm ───────────────────────────────────────────

  @Nested
  @DisplayName("routeByCategory strong")
  class RouteByCategoryStrong {

    @Test
    @DisplayName("strong category calls StrongAgent (covers agentLabel strong arm)")
    void strongCategory() {
      when(strongAgent.chat(eq("sid"), eq("deep question"), any()))
          .thenReturn(strongResult("strong out"));
      assertEquals("strong out", service.routeByCategory("brainiac", "sid", "deep question"));
    }
  }

  // ── verify-strong ─────────────────────────────────────────────────────────

  @Nested
  @DisplayName("verify-strong")
  class VerifyStrong {

    @BeforeEach
    void noTool() {
      when(mcpTools.findMcpTool(anyString())).thenReturn(null);
    }

    @Test
    @DisplayName("VERIFIED verdict returns original response unchanged")
    void verifiedReturnsOriginal() {
      ClusterService svc = verifiedService();
      when(promptClassifier.classify("what is entropy")).thenReturn("brainiac");
      when(strongAgent.chat(eq("s1"), eq("what is entropy"), any()))
          .thenReturn(strongResult("Entropy is disorder."));
      when(critic1Agent.verify(eq("s1:verify"), anyString())).thenReturn("VERIFIED");

      String result = svc.dispatch("what is entropy", null, "s1");
      assertAll(
          () -> assertEquals("Entropy is disorder.", result),
          () -> verify(critic1Agent).verify(eq("s1:verify"), anyString()));
    }

    @Test
    @DisplayName("non-VERIFIED verdict triggers correction pass and returns corrected response")
    void correctionApplied() {
      ClusterService svc = verifiedService();
      when(promptClassifier.classify("explain quantum tunneling")).thenReturn("brainiac");
      when(strongAgent.chat(eq("s2"), eq("explain quantum tunneling"), any()))
          .thenReturn(strongResult("Tunneling happens."));
      when(critic1Agent.verify(eq("s2:verify"), anyString()))
          .thenReturn("The probability formula cited may be inaccurate.");
      when(critic1Agent.correct(eq("s2:verify:correct"), anyString()))
          .thenReturn(
              "Tunneling happens, though the exact probability formula should be verified.");

      String result = svc.dispatch("explain quantum tunneling", null, "s2");
      assertAll(
          () -> assertTrue(result.contains("Tunneling happens")),
          () -> verify(critic1Agent).correct(eq("s2:verify:correct"), anyString()));
    }

    @Test
    @DisplayName("correction pass returning empty falls back to original response")
    void correctionEmptyFallsBack() {
      ClusterService svc = verifiedService();
      when(promptClassifier.classify("explain quantum tunneling")).thenReturn("brainiac");
      when(strongAgent.chat(eq("s2b"), eq("explain quantum tunneling"), any()))
          .thenReturn(strongResult("original"));
      when(critic1Agent.verify(eq("s2b:verify"), anyString())).thenReturn("bad claim");
      when(critic1Agent.correct(eq("s2b:verify:correct"), anyString())).thenReturn("");

      assertEquals("original", svc.dispatch("explain quantum tunneling", null, "s2b"));
    }

    @Test
    @DisplayName("correction pass exception falls back to original response")
    void correctionExceptionFallsBack() {
      ClusterService svc = verifiedService();
      when(promptClassifier.classify("explain quantum tunneling")).thenReturn("brainiac");
      when(strongAgent.chat(eq("s2c"), eq("explain quantum tunneling"), any()))
          .thenReturn(strongResult("original"));
      when(critic1Agent.verify(eq("s2c:verify"), anyString())).thenReturn("bad claim");
      when(critic1Agent.correct(eq("s2c:verify:correct"), anyString()))
          .thenThrow(new RuntimeException("correction down"));

      assertEquals("original", svc.dispatch("explain quantum tunneling", null, "s2c"));
    }

    @Test
    @DisplayName("verifier exception returns original response")
    void verifierExceptionReturnsOriginal() {
      ClusterService svc = verifiedService();
      when(promptClassifier.classify("risky question")).thenReturn("brainiac");
      when(strongAgent.chat(eq("s3"), eq("risky question"), any()))
          .thenReturn(strongResult("original answer"));
      when(critic1Agent.verify(eq("s3:verify"), anyString()))
          .thenThrow(new RuntimeException("verifier down"));

      String result = svc.dispatch("risky question", null, "s3");
      assertEquals("original answer", result);
    }

    @Test
    @DisplayName("verify-strong=false skips verification entirely")
    void disabledSkipsVerification() {
      ClusterService svc = autoUpgradeService();
      when(promptClassifier.classify("simple question")).thenReturn("brainiac");
      when(strongAgent.chat(eq("s4"), eq("simple question"), any()))
          .thenReturn(strongResult("direct answer"));

      String result = svc.dispatch("simple question", null, "s4");
      assertAll(
          () -> assertEquals("direct answer", result),
          () -> verify(critic1Agent, never()).verify(eq("s4:verify"), anyString()));
    }

    @Test
    @DisplayName("Groq enabled — generate() called directly, no strongAgent or verify pass")
    void groqGeneratesBypassesLocal() {
      ClusterService svc = verifiedGroqService();
      when(promptClassifier.classify("what is entropy")).thenReturn("brainiac");
      when(groqVerifier.generate("what is entropy", "g1")).thenReturn("Entropy is disorder.");

      String result = svc.dispatch("what is entropy", null, "g1");
      assertAll(
          () -> assertEquals("Entropy is disorder.", result),
          () -> verify(groqVerifier).generate("what is entropy", "g1"),
          () -> verifyNoInteractions(strongAgent, critic1Agent));
    }

    @Test
    @DisplayName("Groq enabled via routeByCategory — generate() called directly via dispatch")
    void groqGeneratesViaRouteByCategory() {
      ClusterService svc = verifiedGroqService();
      when(promptClassifier.classify("deep question")).thenReturn("brainiac");
      when(groqVerifier.generate("deep question", "g2")).thenReturn("Groq answer.");

      String result = svc.dispatch("deep question", null, "g2");
      assertAll(
          () -> assertEquals("Groq answer.", result),
          () -> verify(groqVerifier).generate("deep question", "g2"),
          () -> verifyNoInteractions(strongAgent, critic1Agent));
    }

    @Test
    @DisplayName("Groq exception falls back to local StrongAgent, Groq still verifies")
    void groqExceptionFallsBackToLocal() {
      ClusterService svc = verifiedGroqService();
      when(promptClassifier.classify("what is entropy")).thenReturn("brainiac");
      when(groqVerifier.generate(anyString())).thenThrow(new RuntimeException("rate limit"));
      when(strongAgent.chat(eq("g3"), eq("what is entropy"), any()))
          .thenReturn(strongResult("Entropy is disorder."));
      when(groqVerifier.verify(anyString())).thenReturn("VERIFIED");

      String result = svc.dispatch("what is entropy", null, "g3");
      assertAll(
          () -> assertEquals("Entropy is disorder.", result),
          () -> verify(strongAgent).chat(eq("g3"), eq("what is entropy"), any()),
          () -> verify(groqVerifier).verify(anyString()),
          () -> verifyNoInteractions(critic1Agent));
    }

    @Test
    @DisplayName("null Groq (not configured) falls back to critic1 verifier")
    void nullGroqFallsBackToCritic1() {
      ClusterService svc = verifiedService(); // groqVerifier=null
      when(promptClassifier.classify("what is entropy")).thenReturn("brainiac");
      when(strongAgent.chat(eq("g4"), eq("what is entropy"), any()))
          .thenReturn(strongResult("Entropy is disorder."));
      when(critic1Agent.verify(eq("g4:verify"), anyString())).thenReturn("VERIFIED");

      String result = svc.dispatch("what is entropy", null, "g4");
      assertAll(
          () -> assertEquals("Entropy is disorder.", result),
          () -> verify(critic1Agent).verify(eq("g4:verify"), anyString()));
    }
  }
}
