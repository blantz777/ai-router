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

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import net.blantz.airouter.code.ProjectScope;
import net.blantz.airouter.config.LocalConfig;
import net.blantz.airouter.config.RequestTokens;
import net.blantz.airouter.effort.ReasoningEffort;
import net.blantz.airouter.registry.BackendRegistry;
import net.blantz.airouter.utils.ProgressContext;
import net.blantz.protocol.backend.ChatBackend;
import net.blantz.protocol.backend.ChatEvent;
import net.blantz.protocol.backend.ChatRequest;
import net.blantz.protocol.backend.ChatSink;
import net.blantz.protocol.backend.ChatTurn;
import net.blantz.protocol.backend.ModelInfo;
import net.blantz.protocol.backend.Protocol;
import org.jspecify.annotations.Nullable;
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
 * a non-streaming request goes through {@link ChatRouting#dispatch}; a streaming one runs a
 * specialist route ({@link ChatRouting#streamByCategory}, or once per duplicate pair for Claude
 * Code, {@link SpecialistCoalescer}), a known model, the Ollama fallback category, a tool route, or
 * the live fast stream ({@link FastStreamService}). Tool progress is forwarded to the client.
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
 *       net.blantz.airouter.provider.ProxyService} (cloud), with failover.
 *   <li><b>FastAgent default</b> — any unmatched model hint routes here (upgraded by the classifier
 *       when {@code cluster.routing.auto-upgrade} is on).
 * </ol>
 *
 * <p>The streaming paths call {@link ChatRouting#resolveStreamingCategory} and then {@link
 * ChatRouting#streamByCategory} or {@link ChatRouting#routeByCategory} for one request; how the
 * decision is shared between the two calls is described on {@link RouteResolver}.
 */
@Service
public class ClusterService implements ChatBackend {

  private final ChatRouting routing;
  private final List<PassthroughRoute> passthroughs;
  private final LocalConfig localConfig;
  private final FastStreamService fastStream;
  private final ToolCallSupport toolCalls;
  private final SpecialistCoalescer coalescer;
  private final NativeToolService nativeTools;
  private final String ollamaFallbackCategory;
  private ProjectScope projects;

  /**
   * Creates the chat backend.
   *
   * @param routing the routing facade
   * @param passthroughs the routes that take a whole request body (vision, apple)
   * @param localConfig deployment-specific configuration (the fast model, the model list)
   * @param fastStream the live fast stream
   * @param toolCalls tool prompt helpers (image-edit follow-ups)
   * @param coalescer answers duplicate specialist requests once
   * @param nativeTools answers requests whose client offers its own tools (native tool calling)
   * @param ollamaFallbackCategory the category for an Ollama client's unknown model ({@code
   *     ollama.fallback-category}; blank streams it from the fast model)
   */
  public ClusterService(
      final ChatRouting routing,
      final List<PassthroughRoute> passthroughs,
      final LocalConfig localConfig,
      final FastStreamService fastStream,
      final ToolCallSupport toolCalls,
      final SpecialistCoalescer coalescer,
      final NativeToolService nativeTools,
      @Value("${ollama.fallback-category:}") final String ollamaFallbackCategory) {
    this.routing = routing;
    this.passthroughs = List.copyOf(passthroughs);
    this.localConfig = localConfig;
    this.fastStream = fastStream;
    this.toolCalls = toolCalls;
    this.coalescer = coalescer;
    this.nativeTools = nativeTools;
    this.ollamaFallbackCategory = ollamaFallbackCategory == null ? "" : ollamaFallbackCategory;
  }

  /**
   * The routing facade (dispatch, categories, model lookups).
   *
   * @return the routing
   */
  public ChatRouting routing() {
    return routing;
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
    if (request.historyAuthoritative())
      routing.useClientHistory(sid, memoryTurns(request.history()));
    if (request.stream()) ProgressContext.set(sink::progress);
    // Spock's project (OpenAI metadata.project) limits code context to that repo.
    final boolean scoped = projects != null && projects.set(sid, projectOf(request));
    // Ai-router#23: metadata.rag_sources limits the knowledge-base search to those sources.
    final boolean ragScoped =
        ragScope != null && ragScope.set(sid, metadata(request, "rag_sources"));
    try {
      // spock#12: what the request did, kept for feedback when it has a client request id.
      net.blantz.airouter.feedback.RequestTrace.during(
          requestIdOf(request),
          sid,
          request.protocol().name(),
          request.model(),
          // Ai-router#1: router.chat.* for every request, read inside the trace (route, model,
          // node).
          () ->
              net.blantz.airouter.service.ChatMetrics.run(
                  request,
                  sink,
                  // Ai-router#5: the client's reasoning effort reaches the gpt-oss calls this
                  // request makes.
                  metered ->
                      ReasoningEffort.during(
                          ReasoningEffort.fromRequest(request.rawBody()),
                          () -> answer(request, sid, metered))));
    } finally {
      if (request.stream()) ProgressContext.clear();
      if (scoped) projects.clear(sid);
      if (ragScoped) ragScope.clear(sid);
    }
  }

  /** {@code metadata.<key>} from the request body, or {@code null}. */
  private static @Nullable JsonNode metadata(final ChatRequest request, final String key) {
    return request.rawBody() == null ? null : request.rawBody().path("metadata").get(key);
  }

  /** {@code metadata.request_id} from the request body (Spock sends one), or {@code null}. */
  private static @Nullable String requestIdOf(final ChatRequest request) {
    final JsonNode id =
        request.rawBody() == null ? null : request.rawBody().path("metadata").path("request_id");
    return id != null && id.isTextual() ? id.asText() : null;
  }

  /** {@code metadata.project} from the request body, or {@code null}. */
  private static @Nullable String projectOf(final ChatRequest request) {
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
  private net.blantz.airouter.rag.RagScope ragScope;

  /**
   * Scopes the knowledge-base search to a request's {@code metadata.rag_sources}. Optional: without
   * it (tests) no scope is set.
   *
   * @param ragScope the per-session source scope
   */
  @Autowired(required = false)
  public void setRagScope(final net.blantz.airouter.rag.RagScope ragScope) {
    this.ragScope = ragScope;
  }

  /** Remembered facts and their commands (Ai-router#15); none in tests that don't set it. */
  private net.blantz.airouter.memory.DurableMemory durable;

  /**
   * Answers "remember …", "forget …" and "what do you remember?" (Ai-router#15).
   *
   * @param durable the durable memory
   */
  @Autowired(required = false)
  public void setDurableMemory(final net.blantz.airouter.memory.DurableMemory durable) {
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
      net.blantz.airouter.feedback.RequestTrace.route("native-tools");
      // The client offers its own tools: the model calls them natively; the client runs the loop.
      nativeTools.answer(request, sink);
      return;
    }
    if (structuredOutput != null && structuredOutput.handles(request)) {
      net.blantz.airouter.feedback.RequestTrace.route("structured");
      // JSON asked for: one call with Ollama's format, no agent or memory (Ai-router#14).
      structuredOutput.answer(request, sink);
      return;
    }
    if (durable != null && !request.has(ChatRequest.Flag.AUXILIARY)) {
      // Ai-router#15: "remember …", "forget …", "what do you remember?" need no model.
      final Optional<String> memoryAnswer = durable.command(request.prompt());
      if (memoryAnswer.isPresent()) {
        net.blantz.airouter.feedback.RequestTrace.route("memory");
        routing.record(request.prompt(), memoryAnswer.get(), sid);
        sink.text(memoryAnswer.get());
        sink.accept(new ChatEvent.Done(0));
        return;
      }
    }
    final String prompt = toolCalls.withImageEdit(request.prompt(), request.history());
    if (!request.stream()) {
      // The usage of a non-streamed answer: what its model calls reported (Ai-router#21).
      final RequestTokens.Counted<String> answer =
          RequestTokens.count(() -> routing.dispatch(prompt, request.model(), sid));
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
            ? routing.resolveSpecialistCategory(model)
            : routing.resolveStreamingCategory(model, prompt, sid);
    if (category != null) {
      if (request.protocol() == Protocol.ANTHROPIC) {
        // Claude Code sends duplicate requests: the first streams, a duplicate gets the whole
        // answer.
        coalescer.stream(
            sid + ":" + category,
            onText -> routing.streamByCategory(category, sid, prompt, onText),
            sink::text);
      } else {
        routing.streamByCategory(category, sid, prompt, sink::text);
      }
      return;
    }
    final Optional<String> fastModel = routing.fastStreamModel(model);
    if (fastModel.isEmpty() && routing.isKnownModel(model)) {
      final RouteDecision decision = routing.decide(prompt, model, sid);
      if (decision.role() == null) {
        // Ai-router#20: a registry model streams (it arrived in one piece).
        routing.streamRegistry(decision, sid, request.history(), request.images(), sink::text);
      } else {
        sink.text(routing.dispatch(prompt, model, sid));
      }
      return;
    }
    if (fastModel.isEmpty()
        && request.protocol() == Protocol.OLLAMA
        && !ollamaFallbackCategory.isBlank()) {
      routing.streamByCategory(ollamaFallbackCategory, sid, prompt, sink::text);
      return;
    }
    // The live stream skips keyword tools and confirmations; a prompt that needs either goes
    // through the fast route, whose tool step answers it.
    final RouteDecision decision = routing.decide(prompt, null, sid);
    if (decision.directTool() != null
        || decision.contextTool() != null
        || decision.confirmationReply()) {
      routing.streamByCategory(Role.FAST.key(), sid, prompt, sink::text);
      return;
    }
    net.blantz.airouter.feedback.RequestTrace.route("fast-stream");
    net.blantz.airouter.feedback.RequestTrace.model(
        fastModel.orElse(localConfig.getDefaultModelName()));
    final int tokens =
        fastStream.stream(
            sid,
            request.history(),
            routing.withSkills(prompt),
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
   * raw passthrough, bypassing the text-only {@link ChatRouting#dispatch} pipeline. See {@link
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
}
