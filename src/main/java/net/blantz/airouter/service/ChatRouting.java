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

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import net.blantz.airouter.classifier.FollowUp;
import net.blantz.airouter.config.LocalConfig;
import net.blantz.airouter.registry.BackendRegistry;
import net.blantz.mcpserver.config.McpToolProvider;
import net.blantz.protocol.backend.ChatTurn;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * The router's routing facade (Ai-router#25, out of {@link ClusterService}): a prompt dispatched by
 * model hint ({@link #dispatch}), a category answered or streamed, and what the chat flow asks
 * about models (specialist category, fast-node model, known model, MCP tool match). See {@link
 * ClusterService} for the dispatch pipeline.
 */
@Service
public class ChatRouting {

  private static final Logger log = LoggerFactory.getLogger(ChatRouting.class);

  private final RouteResolver resolver;
  private final CategoryRouter router;
  private final RegistryDispatcher registry;
  private final KeywordToolDispatcher tools;
  private final ConversationMemoryService memory;
  private final ReviewRouteHandler review;
  private final McpToolProvider mcpTools;
  private final BackendRegistry backendRegistry;
  private final LocalConfig localConfig;

  /**
   * Creates the facade.
   *
   * @param resolver builds each request's route decision
   * @param router runs routing categories and the default route
   * @param registry routes registry models
   * @param tools the keyword MCP tool step
   * @param memory session memory
   * @param review the parallel critic review
   * @param mcpTools MCP tool provider
   * @param backendRegistry backend health and model index
   * @param localConfig deployment-specific configuration (the fast model)
   */
  public ChatRouting(
      final RouteResolver resolver,
      final CategoryRouter router,
      final RegistryDispatcher registry,
      final KeywordToolDispatcher tools,
      final ConversationMemoryService memory,
      final ReviewRouteHandler review,
      final McpToolProvider mcpTools,
      final BackendRegistry backendRegistry,
      final LocalConfig localConfig) {
    this.resolver = resolver;
    this.router = router;
    this.registry = registry;
    this.tools = tools;
    this.memory = memory;
    this.review = review;
    this.mcpTools = mcpTools;
    this.backendRegistry = backendRegistry;
    this.localConfig = localConfig;
  }

  /**
   * The request's route decision.
   *
   * @param prompt the prompt
   * @param modelHint the model asked for, or {@code null}
   * @param sid the session id
   * @return the decision
   */
  public RouteDecision decide(
      final String prompt, final @Nullable String modelHint, final String sid) {
    return resolver.resolve(prompt, modelHint, sid);
  }

  /**
   * Streams a registry model's answer ({@link RegistryDispatcher#stream}).
   *
   * @param decision the request's route decision
   * @param sid the session id
   * @param history the client's earlier turns
   * @param images images attached to the prompt
   * @param onText receives each piece
   */
  public void streamRegistry(
      final RouteDecision decision,
      final String sid,
      final List<ChatTurn> history,
      final List<String> images,
      final java.util.function.Consumer<String> onText) {
    net.blantz.airouter.feedback.RequestTrace.route("registry");
    registry.stream(decision, sid, history, images, onText);
  }

  /**
   * The prompt with any matching skill and remembered facts ({@link CategoryRouter#withSkills}).
   *
   * @param prompt the prompt
   * @return the augmented prompt
   */
  public String withSkills(final String prompt) {
    return router.withSkills(prompt);
  }

  /**
   * Records an exchange answered without an agent in session memory.
   *
   * @param prompt the user's message
   * @param answer the answer
   * @param sid the session id
   */
  public void record(final String prompt, final String answer, final String sid) {
    memory.recordToMemory(prompt, answer, sid);
  }

  /**
   * Routes a prompt to the appropriate agent or backend.
   *
   * @param prompt the user prompt (already stripped of system-reminder noise)
   * @param modelHint optional model name from the request (may be {@code null})
   * @param sessionId optional session ID for memory continuity; a random UUID is used when {@code
   *     null}
   * @return the agent's or backend's text response
   */
  public String dispatch(
      final String prompt, final @Nullable String modelHint, final String sessionId) {
    final String sid = (sessionId != null) ? sessionId : UUID.randomUUID().toString();
    final RouteDecision decision = resolver.resolve(prompt, modelHint, sid);

    // ── Default (no model hint): tool step, then FastAgent or the classifier's pick ──
    if (modelHint == null) return router.fastOrStrong(decision, sid, prompt);

    // ── Dynamic backend registry (includes FastAgent fallback) ──────────
    // A proxied registry model skips keyword tools; an agent-backed one runs them in its route.
    final Role role = decision.role();
    if (role == null) {
      net.blantz.airouter.feedback.RequestTrace.route("registry");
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
      net.blantz.airouter.feedback.RequestTrace.route(Role.FAST.key());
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
    net.blantz.airouter.feedback.RequestTrace.route(category);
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
   * <p>Used by {@link ClusterService#chat} for structured-output requests, which skip
   * classification.
   *
   * @param modelHint the model name from the request (may be {@code null})
   * @return a specialist category, or {@code null} for the fast path
   * @see RouteResolver#specialistCategory
   */
  public @Nullable String resolveSpecialistCategory(final @Nullable String modelHint) {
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
  public @Nullable String resolveStreamingCategory(
      final @Nullable String modelHint, final String prompt, final String sessionId) {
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
  public Optional<String> fastStreamModel(final @Nullable String modelHint) {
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
  public boolean isKnownModel(final @Nullable String modelHint) {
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
  public @Nullable String findMcpTool(final String prompt) {
    final String text = ToolMatchText.of(prompt);
    return text.isEmpty() ? null : mcpTools.findMcpTool(text);
  }
}
