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
package net.blantz.airouter.service;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.service.Result;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import net.blantz.airouter.agents.CoderAgent;
import net.blantz.airouter.agents.Critic1Agent;
import net.blantz.airouter.agents.Critic2Agent;
import net.blantz.airouter.agents.FastAgent;
import net.blantz.airouter.agents.PlannerAgent;
import net.blantz.airouter.agents.RagAgent;
import net.blantz.airouter.agents.StrongAgent;
import net.blantz.airouter.classifier.PromptClassifier;
import net.blantz.airouter.classifier.SemanticRouter;
import net.blantz.airouter.cloud.CloudChain;
import net.blantz.airouter.cloud.CloudGate;
import net.blantz.airouter.cloud.CloudLimits;
import net.blantz.airouter.cloud.CloudModel;
import net.blantz.airouter.cloud.CloudProperties;
import net.blantz.airouter.config.LocalConfig;
import net.blantz.airouter.memory.PendingToolCallStore;
import net.blantz.airouter.memory.SessionMemoryStore;
import net.blantz.airouter.provider.ProxyService;
import net.blantz.airouter.rag.RagProbe;
import net.blantz.airouter.registry.BackendEntry;
import net.blantz.airouter.registry.BackendRegistry;
import net.blantz.airouter.registry.BackendType;
import net.blantz.mcpserver.config.McpToolProvider;

/**
 * The routing object graph wired as Spring wires it — real routing classes over mocked agents,
 * providers and infrastructure — so tests reach every collaborator through constructors instead of
 * reflection. Configure with the fluent setters, then {@link #build()}.
 *
 * <p>The classifier is a spy on the real {@link PromptClassifier}: unstubbed prompts are decided by
 * the real heuristics; {@link #decides} pins a prompt's decision.
 */
final class RoutingFixture {

  final PlannerAgent plannerAgent = mock(PlannerAgent.class);
  final CoderAgent coderAgent = mock(CoderAgent.class);
  final Critic1Agent critic1Agent = mock(Critic1Agent.class);
  final Critic2Agent critic2Agent = mock(Critic2Agent.class);
  final RagAgent ragAgent = mock(RagAgent.class);
  final FastAgent fastAgent = mock(FastAgent.class);
  final StrongAgent strongAgent = mock(StrongAgent.class);
  final McpToolProvider mcpTools = mock(McpToolProvider.class);
  final ToolCallSupport toolCalls = mock(ToolCallSupport.class);
  final FastStreamService fastStream = mock(FastStreamService.class);
  final LocalConfig localConfig = mock(LocalConfig.class);
  final BackendRegistry backendRegistry = mock(BackendRegistry.class);
  final ProxyService proxyService = mock(ProxyService.class);
  final GroqService groqMock = bridged(mock(GroqService.class));
  final GeminiCloudService gemini = bridged(mock(GeminiCloudService.class));
  final AnthropicCloudService anthropic = bridged(mock(AnthropicCloudService.class));
  final OpenRouterService openRouter = mock(OpenRouterService.class);
  final CloudGate gate = mock(CloudGate.class);
  final RagProbe ragProbe = mock(RagProbe.class);
  final PromptClassifier classifier = spy(new PromptClassifier());

  private SessionMemoryStore store;
  private PendingToolCallStore pending;
  private boolean withProbe;
  private GroqService groq;
  private GeminiCloudService geminiBean = gemini;
  private AnthropicCloudService anthropicBean = anthropic;
  private OpenRouterService openRouterBean = openRouter;
  private boolean autoUpgrade;
  private boolean verifyStrong;
  private String provider = "groq";
  private String escalateTo = "none";
  private String ollamaFallback = "";
  private SemanticRouter semantic;

  CloudChain chain;
  ConversationMemoryService memory;
  KeywordToolDispatcher tools;
  RouteResolver resolver;
  AnswerVerifier verifier;
  StrongAnswerService strong;
  ReviewRouteHandler review;
  VisionRouteHandler vision;
  AppleRouteHandler apple;
  CategoryRouter router;
  RegistryDispatcher registry;
  ClusterService service;
  ChatRouting routing;
  SpecialistCoalescer coalescer;

  /** The native tool-calling service; {@code null} wires a disabled one. */
  NativeToolService nativeTools;

  RoutingFixture store(final SessionMemoryStore memoryStore) {
    this.store = memoryStore;
    return this;
  }

  RoutingFixture pending(final PendingToolCallStore pendingStore) {
    this.pending = pendingStore;
    return this;
  }

  /** Wires {@link #ragProbe} (without it, {@code probe} means fast). */
  RoutingFixture probe() {
    this.withProbe = true;
    return this;
  }

  /**
   * Makes a chain's call on a provider mock ({@code generate(model, prompt, sid)}) reach the call
   * the tests stub: {@code generate(prompt)} without a session, {@code generate(prompt, sid)} with
   * one.
   */
  private static <T extends CloudModel> T bridged(final T model) {
    lenient()
        .when(model.generate(any(), anyString(), any()))
        .thenAnswer(
            call -> {
              final String prompt = call.getArgument(1);
              final String sid = call.getArgument(2);
              if (model instanceof GroqService groq) {
                return sid == null ? groq.generate(prompt) : groq.generate(prompt, sid);
              }
              if (model instanceof GeminiCloudService gem) {
                return sid == null ? gem.generate(prompt) : gem.generate(prompt, sid);
              }
              final AnthropicCloudService claude = (AnthropicCloudService) model;
              return sid == null ? claude.generate(prompt) : claude.generate(prompt, sid);
            });
    return model;
  }

  /** Wires {@link #groqMock} as the Groq bean (by default no Groq bean is wired). */
  RoutingFixture groq() {
    this.groq = groqMock;
    return this;
  }

  /** Leaves the Gemini, Anthropic and OpenRouter beans out. */
  RoutingFixture noClouds() {
    this.geminiBean = null;
    this.anthropicBean = null;
    this.openRouterBean = null;
    return this;
  }

  RoutingFixture autoUpgrade() {
    this.autoUpgrade = true;
    return this;
  }

  RoutingFixture verifyStrong() {
    this.verifyStrong = true;
    return this;
  }

  /** Sets {@code ollama.fallback-category}. */
  RoutingFixture ollamaFallback(final String category) {
    this.ollamaFallback = category;
    return this;
  }

  /** Wires a semantic router (by default routing is keyword-only). */
  RoutingFixture semantic(final SemanticRouter router) {
    this.semantic = router;
    return this;
  }

  RoutingFixture escalateTo(final String to) {
    this.escalateTo = to;
    return this;
  }

  RoutingFixture provider(final String brainiacProvider) {
    this.provider = brainiacProvider;
    return this;
  }

  /** Pins the classifier's decision for one prompt. */
  RoutingFixture decides(final String prompt, final String category) {
    return decides(prompt, category, false);
  }

  /** Pins the classifier's decision (and its no-signal flag) for one prompt. */
  RoutingFixture decides(final String prompt, final String category, final boolean fallback) {
    doReturn(new PromptClassifier.Decision(category, "test", fallback))
        .when(classifier)
        .decide(prompt);
    return this;
  }

  /**
   * A real chain over the wired provider mocks: {@code groq} verifies, {@link #escalateTo} takes a
   * flagged answer. The gate lets calls out unless a wired provider says it is blocked, nothing is
   * parked, and a chain's call reaches the provider's {@code generate(prompt[, sid])} that the
   * tests stub.
   */
  private CloudChain chain() {
    final List<CloudModel> wired = new ArrayList<>();
    member(wired, groq, "groq", "Groq");
    member(wired, geminiBean, "gemini", "Gemini");
    member(wired, anthropicBean, "anthropic", "Claude");
    lenient().when(gate.limits()).thenReturn(mock(CloudLimits.class));
    lenient()
        .when(gate.escalateTo())
        .thenReturn(escalateTo == null ? "none" : escalateTo.strip().toLowerCase(Locale.ROOT));
    lenient()
        .when(gate.allowed())
        .thenAnswer(
            call ->
                !(groq != null && groq.isBlocked())
                    && !(geminiBean != null && geminiBean.isBlocked())
                    && !(anthropicBean != null && anthropicBean.isBlocked()));
    return new CloudChain(wired, gate, new CloudProperties());
  }

  private static void member(
      final List<CloudModel> wired, final CloudModel model, final String key, final String label) {
    if (model == null) return;
    lenient().when(model.key()).thenReturn(key);
    lenient().when(model.label()).thenReturn(label);
    lenient().when(model.providerName()).thenReturn(label + " API");
    lenient().when(model.model()).thenReturn(key + "-model");
    wired.add(model);
  }

  /** Stubs the Groq mock's fact-check (the verify chain's first member). */
  void groqVerdict(final String verdict) {
    lenient()
        .when(
            groqMock.instruct(
                eq("groq-model"), eq(CloudPrompts.VERIFY_SYSTEM), anyString(), anyInt()))
        .thenReturn(verdict);
  }

  ClusterService build() {
    memory = new ConversationMemoryService(store);
    tools =
        new KeywordToolDispatcher(
            mcpTools, toolCalls, new ObjectMapper(), fastAgent, memory, pending);
    resolver = new RouteResolver(classifier, withProbe ? ragProbe : null, memory, tools, semantic);
    chain = chain();
    verifier = new AnswerVerifier(chain, critic1Agent, memory, verifyStrong);
    strong = new StrongAnswerService(strongAgent, chain, verifier, provider);
    review = new ReviewRouteHandler(critic1Agent, critic2Agent);
    vision = new VisionRouteHandler(backendRegistry, proxyService);
    apple = new AppleRouteHandler(backendRegistry, proxyService);
    final CloudRouteHandlers clouds = new CloudRouteHandlers();
    router =
        new CategoryRouter(
            List.of(
                new PlanRouteHandler(plannerAgent),
                new CodeRouteHandler(coderAgent),
                review,
                new RagRouteHandler(ragAgent),
                new FastRouteHandler(fastAgent),
                new StrongRouteHandler(strong),
                vision,
                apple,
                clouds.groqRouteHandler(groq),
                clouds.geminiRouteHandler(geminiBean),
                clouds.openRouterRouteHandler(openRouterBean),
                clouds.anthropicRouteHandler(anthropicBean)),
            tools,
            resolver,
            strong,
            localConfig,
            autoUpgrade);
    registry = new RegistryDispatcher(backendRegistry, proxyService, router);
    coalescer = new SpecialistCoalescer();
    routing =
        new ChatRouting(
            resolver,
            router,
            registry,
            tools,
            memory,
            review,
            mcpTools,
            backendRegistry,
            localConfig);
    service =
        new ClusterService(
            routing,
            List.of(vision, apple),
            localConfig,
            fastStream,
            new ToolCallSupport(),
            coalescer,
            nativeTools != null
                ? nativeTools
                : new NativeToolService(
                    backendRegistry,
                    false,
                    "code",
                    false,
                    8192,
                    java.net.http.HttpClient.newHttpClient()),
            ollamaFallback);
    return service;
  }

  // ── Shared test data ──────────────────────────────────────────────────────

  /** A StrongAgent result with no retrieved chunks or tool calls (so verification runs). */
  static Result<String> strongResult(final String text) {
    return Result.<String>builder()
        .content(text)
        .sources(List.of())
        .toolExecutions(List.of())
        .build();
  }

  static BackendEntry ollamaBackend(final String id, final String defaultModel, final String role) {
    return new BackendEntry(
        id, "http://host:11434", BackendType.OLLAMA, role, "", id, defaultModel, "120s");
  }

  static BackendEntry cloudBackend(final String id, final BackendType type) {
    return new BackendEntry(id, "http://host", type, "fast", "key", id, "cloud-model", "120s");
  }

  /** An unclassified decision for a prompt with no memory, alias or tool match. */
  static RouteDecision plain(final String prompt, final String sid) {
    return new RouteDecision(
        prompt,
        sid,
        null,
        null,
        prompt,
        prompt,
        new PromptClassifier.Decision("fast", "test", false),
        null,
        null,
        false,
        null,
        null,
        false);
  }
}
