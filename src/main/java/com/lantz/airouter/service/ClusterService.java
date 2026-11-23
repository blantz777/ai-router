package com.lantz.airouter.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.lantz.airouter.classifier.FollowUp;
import com.lantz.airouter.code.ProjectScope;
import com.lantz.airouter.config.LocalConfig;
import com.lantz.airouter.config.RequestTokens;
import com.lantz.airouter.effort.ReasoningEffort;
import com.lantz.airouter.registry.BackendRegistry;
import com.lantz.airouter.utils.ProgressContext;
import com.lantz.mcpserver.config.McpToolProvider;
import com.lantz.protocol.backend.ChatBackend;
import com.lantz.protocol.backend.ChatEvent;
import com.lantz.protocol.backend.ChatRequest;
import com.lantz.protocol.backend.ChatSink;
import com.lantz.protocol.backend.ChatTurn;
import com.lantz.protocol.backend.ModelInfo;
import com.lantz.protocol.backend.Protocol;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import lombok.Getter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * The router's {@link ChatBackend}: answers every wire protocol's chats ({@link #chat}), as a
 * facade over the routing classes.
 *
 * <h2>Answering a chat</h2>
 *
 * One flow for every protocol ({@link #chat}): adopt the client's history when it is authoritative;
 * answer a client tool result or request a client tool ({@link ClientToolResponder}); a
 * non-streaming request goes through {@link #dispatch}; a streaming one runs a specialist route
 * ({@link #streamByCategory}, or once per duplicate pair for Claude Code, {@link
 * SpecialistCoalescer}), a known model, the Ollama fallback category, a tool route, or the live
 * fast stream ({@link FastStreamService}). Tool progress is forwarded to the client.
 *
 * <h2>Dispatch pipeline</h2>
 *
 * Each request is resolved once by {@link RouteResolver} into a {@link RouteDecision} (alias,
 * follow-up-aware routing and search text, MCP tool match; the {@code auto} classification on
 * demand), which every step then reads.
 *
 * <ol>
 *   <li><b>MCP tool detection</b> — a pending confirmation or a keyword tool match (direct, or
 *       through the previous user turn) is answered first ({@link KeywordToolDispatcher#toolStep}),
 *       once per request, by every route — except a registry model proxied to its backend, which
 *       never runs keyword tools.
 *   <li><b>Short role aliases</b> — static entries ({@link RouteResolver#SHORT_ALIASES}) that map
 *       directly to a specialist agent or cloud provider ({@link CategoryRouter}). {@code brainiac}
 *       routes through {@code cluster.brainiac.provider} (default {@code groq}); {@code groq}/
 *       {@code gemini}/{@code anthropic} select a specific cloud provider directly; {@code auto}
 *       classifies the prompt. Claude Code model names ({@code claude-sonnet-4-6}, etc.) are
 *       intentionally absent — they fall through to FastAgent, which is correct.
 *   <li><b>Dynamic backend registry</b> — {@link RegistryDispatcher}: a model the {@link
 *       BackendRegistry} knows is routed to that backend's agent (Ollama) or forwarded via {@link
 *       com.lantz.airouter.provider.ProxyService} (cloud), with failover.
 *   <li><b>FastAgent default</b> — any unmatched model hint routes here (upgraded by the classifier
 *       when {@code cluster.routing.auto-upgrade} is on).
 * </ol>
 *
 * <p>The streaming paths call {@link #resolveStreamingCategory} and then {@link #streamByCategory}
 * or {@link #routeByCategory} for one request; how the decision is shared between the two calls is
 * described on {@link RouteResolver}.
 */
@Service
public class ClusterService implements ChatBackend {

  private static final Logger log = LoggerFactory.getLogger(ClusterService.class);

  private final RouteResolver resolver;
  private final CategoryRouter router;
  private final RegistryDispatcher registry;
  private final KeywordToolDispatcher tools;
  private final ConversationMemoryService memory;
  private final ReviewRouteHandler review;
  private final List<PassthroughRoute> passthroughs;
  private final McpToolProvider mcpTools;
  @Getter private final BackendRegistry backendRegistry;
  private final LocalConfig localConfig;
  private final FastStreamService fastStream;
  private final ClientToolResponder clientTools;
  private final ToolCallSupport toolCalls;
  private final SpecialistCoalescer coalescer;
  private final NativeToolService nativeTools;
  private final String ollamaFallbackCategory;
  private ProjectScope projects;

  /**
   * Creates the facade.
   *
   * @param resolver builds each request's route decision
   * @param router runs routing categories and the default route
   * @param registry routes registry models
   * @param tools the keyword MCP tool step
   * @param memory session memory
   * @param review the parallel critic review
   * @param passthroughs the routes that take a whole request body (vision, apple)
   * @param mcpTools MCP tool provider
   * @param backendRegistry backend health and model index
   * @param localConfig deployment-specific configuration (the fast model, the model list)
   * @param fastStream the live fast stream
   * @param clientTools client-executed tools (Claude Code)
   * @param toolCalls tool prompt helpers (image-edit follow-ups)
   * @param coalescer answers duplicate specialist requests once
   * @param nativeTools answers requests whose client offers its own tools (native tool calling)
   * @param ollamaFallbackCategory the category for an Ollama client's unknown model ({@code
   *     ollama.fallback-category}; blank streams it from the fast model)
   */
  public ClusterService(
      final RouteResolver resolver,
      final CategoryRouter router,
      final RegistryDispatcher registry,
      final KeywordToolDispatcher tools,
      final ConversationMemoryService memory,
      final ReviewRouteHandler review,
      final List<PassthroughRoute> passthroughs,
      final McpToolProvider mcpTools,
      final BackendRegistry backendRegistry,
      final LocalConfig localConfig,
      final FastStreamService fastStream,
      final ClientToolResponder clientTools,
      final ToolCallSupport toolCalls,
      final SpecialistCoalescer coalescer,
      final NativeToolService nativeTools,
      @Value("${ollama.fallback-category:}") final String ollamaFallbackCategory) {
    this.resolver = resolver;
    this.router = router;
    this.registry = registry;
    this.tools = tools;
    this.memory = memory;
    this.review = review;
    this.passthroughs = List.copyOf(passthroughs);
    this.mcpTools = mcpTools;
    this.backendRegistry = backendRegistry;
    this.localConfig = localConfig;
    this.fastStream = fastStream;
    this.clientTools = clientTools;
    this.toolCalls = toolCalls;
    this.coalescer = coalescer;
    this.nativeTools = nativeTools;
    this.ollamaFallbackCategory = ollamaFallbackCategory == null ? "" : ollamaFallbackCategory;
  }

  // ── ChatBackend ───────────────────────────────────────────────────────────

  /**
   * Answers a chat from any protocol. See the class comment for the flow; every step is the same
   * for every protocol except where noted:
   *
   * <ul>
   *   <li>A Gemini scorer call ({@link ChatRequest.Flag#AUXILIARY}) runs on the session's {@code
   *       :scorer} twin, which keeps it out of the conversation's memory and off keyword tools.
   *   <li>The {@code ollama.fallback-category} applies to Ollama clients only (Reins can't pick a
   *       model; Claude Code's own model names must stay on the fast stream).
   *   <li>A Claude Code specialist answer arrives in one piece, shared by a duplicate request.
   * </ul>
   *
   * @param request the decoded request
   * @param sink receives the answer
   */
  @Override
  public void chat(final ChatRequest request, final ChatSink sink) {
    final String sid = sessionFor(request);
    if (request.historyAuthoritative()) useClientHistory(sid, memoryTurns(request.history()));
    if (request.stream()) ProgressContext.set(sink::progress);
    // Spock's project (OpenAI metadata.project) limits code context to that repo.
    final boolean scoped = projects != null && projects.set(sid, projectOf(request));
    // Ai-router#23: metadata.rag_sources limits the knowledge-base search to those sources.
    final boolean ragScoped =
        ragScope != null && ragScope.set(sid, metadata(request, "rag_sources"));
    try {
      // spock#12: what the request did, for feedback on its answer (a client's request id only).
      com.lantz.airouter.feedback.RequestTrace.during(
          requestIdOf(request),
          sid,
          request.protocol().name(),
          request.model(),
          // Ai-router#5: the client's reasoning effort reaches the gpt-oss calls this request
          // makes.
          () ->
              ReasoningEffort.during(
                  ReasoningEffort.fromRequest(request.rawBody()),
                  () -> answer(request, sid, sink)));
    } finally {
      if (request.stream()) ProgressContext.clear();
      if (scoped) projects.clear(sid);
      if (ragScoped) ragScope.clear(sid);
    }
  }

  /** {@code metadata.<key>} from the request body, or {@code null}. */
  private static JsonNode metadata(final ChatRequest request, final String key) {
    return request.rawBody() == null ? null : request.rawBody().path("metadata").get(key);
  }

  /** {@code metadata.request_id} from the request body (Spock sends one), or {@code null}. */
  private static String requestIdOf(final ChatRequest request) {
    final JsonNode id =
        request.rawBody() == null ? null : request.rawBody().path("metadata").path("request_id");
    return id != null && id.isTextual() ? id.asText() : null;
  }

  /** {@code metadata.project} from the request body, or {@code null}. */
  private static String projectOf(final ChatRequest request) {
    final JsonNode project =
        request.rawBody() == null ? null : request.rawBody().path("metadata").path("project");
    return project != null && project.isTextual() ? project.asText() : null;
  }

  /**
   * Scopes code context to a request's project. Optional: without it (tests) no scope is set.
   *
   * @param projects the per-session project scope
   */
  @Autowired(required = false)
  public void setProjectScope(final ProjectScope projects) {
    this.projects = projects;
  }

  /** The knowledge-base sources a request names; none in tests that don't set it. */
  private com.lantz.airouter.rag.RagScope ragScope;

  /**
   * Scopes the knowledge-base search to a request's {@code metadata.rag_sources}. Optional: without
   * it (tests) no scope is set.
   *
   * @param ragScope the per-session source scope
   */
  @Autowired(required = false)
  public void setRagScope(final com.lantz.airouter.rag.RagScope ragScope) {
    this.ragScope = ragScope;
  }

  /** Remembered facts and their commands (Ai-router#15); none in tests that don't set it. */
  private com.lantz.airouter.memory.DurableMemory durable;

  /**
   * Answers "remember …", "forget …" and "what do you remember?" (Ai-router#15).
   *
   * @param durable the durable memory
   */
  @Autowired(required = false)
  public void setDurableMemory(final com.lantz.airouter.memory.DurableMemory durable) {
    this.durable = durable;
  }

  /** Answers requests that ask for JSON on local routes; none in tests that don't set it. */
  private StructuredOutputService structuredOutput;

  /**
   * Answers structured-output requests with Ollama's {@code format} (Ai-router#14).
   *
   * @param structuredOutput the service
   */
  @Autowired(required = false)
  public void setStructuredOutput(final StructuredOutputService structuredOutput) {
    this.structuredOutput = structuredOutput;
  }

  private void answer(final ChatRequest request, final String sid, final ChatSink sink) {
    if (nativeTools.handles(request)) {
      com.lantz.airouter.feedback.RequestTrace.route("native-tools");
      // The client offers its own tools: the model calls them natively; the client runs the loop.
      nativeTools.answer(request, sink);
      return;
    }
    if (request.toolResult() != null) {
      clientTools.answerToolResult(
          request, narration -> dispatch(narration, request.model(), sid), sink);
      return;
    }
    if (structuredOutput != null && structuredOutput.handles(request)) {
      com.lantz.airouter.feedback.RequestTrace.route("structured");
      // JSON asked for: one call with Ollama's format, no agent or memory (Ai-router#14).
      structuredOutput.answer(request, sink);
      return;
    }
    if (durable != null && !request.has(ChatRequest.Flag.AUXILIARY)) {
      // Ai-router#15: "remember …", "forget …", "what do you remember?" need no model.
      final Optional<String> memoryAnswer = durable.command(request.prompt());
      if (memoryAnswer.isPresent()) {
        com.lantz.airouter.feedback.RequestTrace.route("memory");
        memory.recordToMemory(request.prompt(), memoryAnswer.get(), sid);
        sink.text(memoryAnswer.get());
        sink.accept(new ChatEvent.Done(0));
        return;
      }
    }
    final String prompt = toolCalls.withImageEdit(request.prompt(), request.history());
    if (request.has(ChatRequest.Flag.CLIENT_TOOLS)) {
      final String tool = request.slashTool() != null ? request.slashTool() : findMcpTool(prompt);
      if (tool != null) {
        clientTools.requestToolUse(tool, prompt, sink);
        return;
      }
    }
    if (!request.stream()) {
      // The usage of a non-streamed answer: what its model calls reported (Ai-router#21).
      final RequestTokens.Counted<String> answer =
          RequestTokens.count(() -> dispatch(prompt, request.model(), sid));
      sink.text(answer.value());
      sink.accept(new ChatEvent.Done(answer.outputTokens(), answer.inputTokens()));
      return;
    }
    streamAnswer(request, prompt, sid, sink);
  }

  private void streamAnswer(
      final ChatRequest request, final String prompt, final String sid, final ChatSink sink) {
    final String model = request.model();
    final String category =
        request.has(ChatRequest.Flag.STRUCTURED_OUTPUT)
            ? resolveSpecialistCategory(model)
            : resolveStreamingCategory(model, prompt, sid);
    if (category != null) {
      if (request.protocol() == Protocol.ANTHROPIC) {
        // Claude Code sends duplicate requests: the first streams, a duplicate gets the whole
        // answer.
        coalescer.stream(
            sid + ":" + category,
            onText -> streamByCategory(category, sid, prompt, onText),
            sink::text);
      } else {
        streamByCategory(category, sid, prompt, sink::text);
      }
      return;
    }
    final Optional<String> fastModel = fastStreamModel(model);
    if (fastModel.isEmpty() && isKnownModel(model)) {
      final RouteDecision decision = resolver.resolve(prompt, model, sid);
      if (decision.role() == null) {
        // Ai-router#20: a registry model streams (it arrived in one piece).
        com.lantz.airouter.feedback.RequestTrace.route("registry");
        registry.stream(decision, sid, request.history(), request.images(), sink::text);
      } else {
        sink.text(dispatch(prompt, model, sid));
      }
      return;
    }
    if (fastModel.isEmpty()
        && request.protocol() == Protocol.OLLAMA
        && !ollamaFallbackCategory.isBlank()) {
      streamByCategory(ollamaFallbackCategory, sid, prompt, sink::text);
      return;
    }
    // The live stream skips keyword tools and confirmations; a prompt that needs either goes
    // through the fast route, whose tool step answers it.
    final RouteDecision decision = resolver.resolve(prompt, null, sid);
    if (decision.directTool() != null
        || decision.contextTool() != null
        || decision.confirmationReply()) {
      streamByCategory(Role.FAST.key(), sid, prompt, sink::text);
      return;
    }
    com.lantz.airouter.feedback.RequestTrace.route("fast-stream");
    com.lantz.airouter.feedback.RequestTrace.model(
        fastModel.orElse(localConfig.getDefaultModelName()));
    final int tokens =
        fastStream.stream(
            sid,
            request.history(),
            router.withSkills(prompt),
            request.images(),
            fastModel.orElse(null),
            sink::text);
    sink.accept(new ChatEvent.Done(tokens));
  }

  private static String sessionFor(final ChatRequest request) {
    final String sid =
        request.sessionId() != null ? request.sessionId() : UUID.randomUUID().toString();
    return request.has(ChatRequest.Flag.AUXILIARY) ? sid + RouteDecision.SCORER_SUFFIX : sid;
  }

  /** The turns memory holds: user and assistant text (an Ollama client may send others). */
  private static List<ChatTurn> memoryTurns(final List<ChatTurn> history) {
    return history.stream()
        .filter(t -> "user".equals(t.role()) || "assistant".equals(t.role()))
        .filter(t -> !t.text().isBlank())
        .toList();
  }

  /**
   * The models to advertise: the live registry models plus the role shortcuts.
   *
   * @return the models
   */
  @Override
  public List<ModelInfo> models() {
    return Arrays.stream(localConfig.getModelsList())
        .map(e -> new ModelInfo(e[0], e.length > 1 ? e[1] : e[0]))
        .toList();
  }

  /**
   * The fast model, named in responses to requests that name none.
   *
   * @return the fast model's name
   */
  @Override
  public String defaultModel() {
    return localConfig.getDefaultModelName();
  }

  /**
   * Handles a model whose route takes the whole request body ({@code vision}, {@code apple}) as a
   * raw passthrough, bypassing the text-only {@link #dispatch} pipeline. See {@link
   * PassthroughRoute}.
   *
   * @param request the request; {@link ChatRequest#rawBody()} is the OpenAI-format body
   * @return the backend's raw response, or {@link Optional#empty()} if no passthrough route takes
   *     the model
   */
  @Override
  public Optional<JsonNode> passthrough(final ChatRequest request) {
    if (request.rawBody() == null) return Optional.empty();
    for (final PassthroughRoute route : passthroughs) {
      final Optional<JsonNode> raw = route.passthrough(request.rawBody(), request.model());
      if (raw.isPresent()) return raw;
    }
    return Optional.empty();
  }

  // ── Routing ───────────────────────────────────────────────────────────────

  /**
   * Routes a prompt to the appropriate agent or backend.
   *
   * @param prompt the user prompt (already stripped of system-reminder noise)
   * @param modelHint optional model name from the request (may be {@code null})
   * @param sessionId optional session ID for memory continuity; a random UUID is used when {@code
   *     null}
   * @return the agent's or backend's text response
   */
  public String dispatch(final String prompt, final String modelHint, final String sessionId) {
    final String sid = (sessionId != null) ? sessionId : UUID.randomUUID().toString();
    final RouteDecision decision = resolver.resolve(prompt, modelHint, sid);

    // ── Default (no model hint): tool step, then FastAgent or the classifier's pick ──
    if (modelHint == null) return router.fastOrStrong(decision, sid, prompt);

    // ── Dynamic backend registry (includes FastAgent fallback) ──────────
    // A proxied registry model skips keyword tools; an agent-backed one runs them in its route.
    final Role role = decision.role();
    if (role == null) {
      com.lantz.airouter.feedback.RequestTrace.route("registry");
      return registry.dispatch(decision, sid);
    }

    // ── Short role aliases: the keyword-tool step first (scorer sessions excluded) ──
    final Optional<String> toolAnswer = tools.toolStep(decision, sid, prompt);
    if (toolAnswer.isPresent()) return toolAnswer.get();
    final RouteDecision routed = decision.afterToolStep();
    if (role == Role.AUTO) {
      final RouteDecision classified = resolver.classified(routed);
      log.info("Dispatch: auto → classifier='{}' session={}", classified.category(), sid);
      return router.route(classified, classified.category(), sid, prompt);
    }
    if (role == Role.FAST) {
      com.lantz.airouter.feedback.RequestTrace.route(Role.FAST.key());
      log.info("Dispatch: alias 'fast' → FastAgent session={}", sid);
      return router.fast(routed, sid, prompt);
    }
    log.info("Dispatch: alias '{}' → category='{}' session={}", modelHint, role.key(), sid);
    return router.route(routed, role.key(), sid, prompt);
  }

  /**
   * Dispatches a prompt to the agent corresponding to a routing category.
   *
   * <p>Valid categories: {@code "plan"} → PlannerAgent, {@code "code"} → CoderAgent, {@code
   * "review"} → parallel Critic 1 + Critic 2, {@code "rag"} → RagAgent, {@code "brainiac"} → the
   * brainiac provider, {@code "groq"}/{@code "gemini"}/{@code "anthropic"} → that cloud provider,
   * {@code "vision"} → refused (text only), any other value → FastAgent. A pending confirmation or
   * an MCP tool match answers first.
   *
   * @param category routing category string
   * @param sid session ID for agent memory
   * @param prompt the user prompt
   * @return the agent's response text
   */
  public String routeByCategory(final String category, final String sid, final String prompt) {
    return router.route(resolver.decisionFor(sid, prompt), category, sid, prompt);
  }

  /**
   * Streams a category's answer, each piece handed to {@code onText} as it is written: {@code rag},
   * {@code plan}, {@code code}, {@code review} (Critic 1 live, then Critic 2 whole) and {@code
   * brainiac} on the local StrongAgent. Other categories (fast, vision, cloud, and a prompt
   * answered by a pending confirmation or an MCP tool) go through {@link #routeByCategory} and
   * arrive as one piece.
   *
   * @param category routing category string
   * @param sessionId session ID for agent memory (a random one when {@code null})
   * @param prompt the user prompt
   * @param onText receives each piece of the answer, in order
   */
  public void streamByCategory(
      final String category,
      final String sessionId,
      final String prompt,
      final Consumer<String> onText) {
    final String sid = (sessionId != null) ? sessionId : UUID.randomUUID().toString();
    com.lantz.airouter.feedback.RequestTrace.route(category);
    router.stream(resolver.decisionFor(sid, prompt), category, sid, prompt, onText);
  }

  /**
   * Runs {@code Critic1Agent} (correctness) and {@code Critic2Agent} (design/security) concurrently
   * and merges their reports into a single Markdown string.
   *
   * @param sessionId the session ID used for agent memory
   * @param code the code to review
   * @return a Markdown string with both critics' reports separated by a horizontal rule
   * @see ReviewRouteHandler#parallelCriticReview
   */
  public String parallelCriticReview(final String sessionId, final String code) {
    return review.parallelCriticReview(sessionId, code);
  }

  // ── Accessors ─────────────────────────────────────────────────────────────

  /**
   * Returns the specialist routing category for a model hint, or {@code null} if the hint should
   * fall through to FastAgent.
   *
   * <p>Used by {@link #chat} for structured-output requests, which skip classification.
   *
   * @param modelHint the model name from the request (may be {@code null})
   * @return a specialist category, or {@code null} for the fast path
   * @see RouteResolver#specialistCategory
   */
  public String resolveSpecialistCategory(final String modelHint) {
    return resolver.specialistCategory(modelHint);
  }

  /**
   * Resolves the route for a streaming request. {@code auto} runs the classifier (and the RAG
   * probe), like non-streaming {@code auto}: a {@code fast} result returns {@code null} so the
   * caller streams live from the fast model, anything else names the specialist to run. Every other
   * hint resolves as {@link #resolveSpecialistCategory}.
   *
   * <p>With a session, a follow-up is classified and probed together with the question it refers
   * back to (see {@link FollowUp}), and the decision is kept for the {@link #streamByCategory} or
   * {@link #routeByCategory} call that follows.
   *
   * @param modelHint the model name from the request (may be {@code null})
   * @param prompt the user prompt
   * @param sessionId the session id (may be {@code null})
   * @return the specialist category, or {@code null} for the live fast stream
   */
  public String resolveStreamingCategory(
      final String modelHint, final String prompt, final String sessionId) {
    return resolver.streamingCategory(modelHint, prompt, sessionId);
  }

  /**
   * Replaces the session's chat memory with the turns the client sent.
   *
   * @see ConversationMemoryService#useClientHistory
   */
  public void useClientHistory(final String sessionId, final List<ChatTurn> turns) {
    resolver.forget(sessionId);
    memory.useClientHistory(sessionId, turns);
  }

  /**
   * Returns the model to stream live from the fast node for a model hint.
   *
   * <p>{@code "fast"} and {@code "auto"} resolve to the fast backend's default model (callers send
   * {@code auto} here only after {@link #resolveStreamingCategory} classified it as fast). A model
   * the registry finds on the fast node itself streams as-is. Anything else is empty, so the Ollama
   * streaming path dispatches it or applies {@code ollama.fallback-category}.
   *
   * @param modelHint the model name from the request (may be {@code null})
   * @return the model to stream from the fast node, or empty if it isn't served there
   */
  public Optional<String> fastStreamModel(final String modelHint) {
    if (modelHint == null || modelHint.isBlank()) return Optional.empty();
    final Role role = RouteResolver.aliasRole(modelHint);
    if (role == Role.FAST || role == Role.AUTO) {
      return Optional.of(localConfig.getDefaultModelName());
    }
    if (role != null) return Optional.empty();
    final String fastUrl = localConfig.getDefaultModelUrl();
    return backendRegistry.resolve(modelHint).stream().anyMatch(b -> fastUrl.equals(b.url()))
        ? Optional.of(modelHint)
        : Optional.empty();
  }

  /**
   * Returns whether {@link #dispatch} can route this hint: a short role alias, or a model some
   * healthy backend in the registry serves.
   *
   * @param modelHint the model name from the request (may be {@code null})
   * @return {@code true} for a known alias or registry model
   */
  public boolean isKnownModel(final String modelHint) {
    if (modelHint == null || modelHint.isBlank()) return false;
    return RouteResolver.aliasRole(modelHint) != null
        || !backendRegistry.resolve(modelHint).isEmpty();
  }

  /**
   * Returns the short role-alias map (static constant, read-only).
   *
   * @return map of model-name alias → routing role
   */
  public Map<String, Role> getShortAliases() {
    return RouteResolver.SHORT_ALIASES;
  }

  /**
   * Delegates to {@link McpToolProvider#findMcpTool(String)}, matching only the typed words (fenced
   * code blocks left out, {@link ToolMatchText}).
   *
   * @param prompt the user prompt to match against tool predicates
   * @return the matching tool name, or {@code null} if no tool matches
   * @see McpToolProvider#findMcpTool(String)
   */
  public String findMcpTool(final String prompt) {
    final String text = ToolMatchText.of(prompt);
    return text.isEmpty() ? null : mcpTools.findMcpTool(text);
  }
}
