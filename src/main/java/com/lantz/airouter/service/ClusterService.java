package com.lantz.airouter.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lantz.airouter.agents.*;
import com.lantz.airouter.classifier.FollowUp;
import com.lantz.airouter.classifier.PromptClassifier;
import com.lantz.airouter.memory.PendingToolCallStore;
import com.lantz.airouter.memory.SessionMemoryStore;
import com.lantz.airouter.provider.ProxyService;
import com.lantz.airouter.rag.RagProbe;
import com.lantz.airouter.registry.BackendEntry;
import com.lantz.airouter.registry.BackendRegistry;
import com.lantz.airouter.tools.ClusterToolDefinition;
import com.lantz.airouter.utils.ToolUtils;
import com.lantz.mcpserver.config.McpToolProvider;
import com.lantz.protocol.interfaces.ChatTurn;
import com.lantz.protocol.interfaces.DispatchService;
import com.lantz.protocol.interfaces.LocalConfig;
import com.lantz.protocol.utils.MissingToolArgumentsException;
import com.lantz.protocol.utils.ProtocolUtils;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ChatMessageType;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.invocation.InvocationParameters;
import dev.langchain4j.rag.content.Content;
import dev.langchain4j.service.Result;
import dev.langchain4j.service.tool.ToolExecution;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.function.Consumer;
import lombok.Getter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * Private-cluster implementation of {@link DispatchService}.
 *
 * <h2>Dispatch pipeline (three steps)</h2>
 *
 * <ol>
 *   <li><b>MCP tool detection</b> — checked first across all protocols so tool invocations are
 *       handled before any model routing.
 *   <li><b>Short role aliases</b> — static entries ({@code planner}, {@code coder}, {@code critic},
 *       {@code review}, {@code rag}, {@code fast}, {@code vision}, {@code groq}, {@code gemini},
 *       {@code anthropic}, {@code auto}) that map directly to a specialist agent or cloud provider.
 *       {@code brainiac} routes through {@code cluster.brainiac.provider} (default {@code groq});
 *       {@code groq}/{@code gemini}/{@code anthropic} bypass that switch to select a specific cloud
 *       provider directly. Claude Code model names ({@code claude-sonnet-4-6}, etc.) are
 *       intentionally absent — they fall through to FastAgent, which is correct.
 *   <li><b>Dynamic backend registry</b> — {@link BackendRegistry} holds the live set of models
 *       discovered from all configured backends. If the requested model is found, the call is
 *       routed to that backend's agent (Ollama) or forwarded via {@link ProxyService} (cloud).
 *       Failover iterates the ordered candidate list; backends that fail are marked unhealthy.
 *   <li><b>FastAgent default</b> — any unmatched model hint routes here.
 * </ol>
 */
@Service
public class ClusterService implements DispatchService {

  private static final Logger log = LoggerFactory.getLogger(ClusterService.class);

  private static final String WEB_SEARCH = "web_search";

  /**
   * Static role-alias map. These seven entries are the only hard-coded model name mappings in the
   * system. Every other model name is resolved dynamically by {@link BackendRegistry}.
   */
  private static final Map<String, Role> SHORT_ALIASES =
      Map.ofEntries(
          Map.entry("planner", Role.PLAN),
          Map.entry("coder", Role.CODE),
          Map.entry("critic", Role.REVIEW),
          Map.entry("review", Role.REVIEW),
          Map.entry("rag", Role.RAG),
          Map.entry("documents", Role.RAG),
          Map.entry("brainiac", Role.STRONG),
          Map.entry("fast", Role.FAST),
          Map.entry("vision", Role.VISION),
          Map.entry("groq", Role.GROQ),
          Map.entry("gemini", Role.GEMINI),
          Map.entry("anthropic", Role.ANTHROPIC),
          Map.entry("auto", Role.AUTO));

  // ── Agents ────────────────────────────────────────────────────────────────
  private final PlannerAgent plannerAgent;
  private final CoderAgent coderAgent;
  private final Critic1Agent critic1Agent;
  private final Critic2Agent critic2Agent;
  private final RagAgent ragAgent;
  private final FastAgent fastAgent;
  private final StrongAgent strongAgent;

  // ── Infrastructure ────────────────────────────────────────────────────────
  private final McpToolProvider mcpTools;
  private final PromptClassifier promptClassifier;
  private final LocalConfig localConfig;
  private final ProtocolUtils protocolUtils;
  private final ObjectMapper objectMapper;
  @Getter private final BackendRegistry backendRegistry;
  private final ProxyService proxyService;
  private final boolean autoUpgrade;
  private final boolean verifyStrong;
  private final GroqService groqVerifier;
  private final GeminiCloudService geminiService;
  private final AnthropicCloudService anthropicCloudService;
  private final String brainiacProvider;

  @Autowired(required = false)
  private SessionMemoryStore sessionMemoryStore;

  @Autowired(required = false)
  private PendingToolCallStore pendingToolCallStore;

  /** Resolves the classifier's {@code probe} category; when absent, {@code probe} means fast. */
  @Autowired(required = false)
  private RagProbe ragProbe;

  /**
   * Creates a {@code ClusterService} with all required agents and services injected by Spring.
   *
   * @param plannerAgent planner LangChain4j agent
   * @param coderAgent coder LangChain4j agent
   * @param critic1Agent first critic agent (correctness)
   * @param critic2Agent second critic agent (design/security)
   * @param ragAgent retrieval-augmented generation agent
   * @param fastAgent general-purpose fast agent
   * @param strongAgent high-capability agent for complex prompts (temporarily wired to fastModel)
   * @param mcpTools MCP tool provider
   * @param localConfig deployment-specific configuration
   * @param protocolUtils SSE/streaming helpers
   * @param objectMapper shared Jackson mapper
   * @param backendRegistry backend health and model index
   * @param proxyService forward-proxy for non-Ollama backends
   * @param promptClassifier heuristic prompt classifier for auto routing
   * @param groqVerifier Groq-backed fact-check pass run against StrongAgent responses when {@code
   *     cluster.routing.verify-strong} is enabled
   * @param autoUpgrade when {@code true} ({@code cluster.routing.auto-upgrade}, default {@code
   *     true}), the default/{@code auto} route consults the {@link PromptClassifier} and upgrades
   *     to {@code StrongAgent} or another specialist instead of always using FastAgent
   * @param verifyStrong when {@code true} ({@code cluster.routing.verify-strong}, default {@code
   *     true}), StrongAgent responses are passed to a fast verification pass that flags uncertain
   *     claims and appends a caveat when any are found
   * @param geminiService directly-selectable Gemini cloud provider (also usable as the {@code
   *     brainiac} backend via {@code cluster.brainiac.provider=gemini})
   * @param anthropicCloudService directly-selectable Anthropic cloud provider (also usable as the
   *     {@code brainiac} backend via {@code cluster.brainiac.provider=anthropic})
   * @param brainiacProvider which provider backs the {@code brainiac} alias: {@code "groq"}
   *     (default, preserves prior behaviour), {@code "gemini"}, {@code "anthropic"}, or {@code
   *     "local"}. Falls back to the local {@code StrongAgent} + verification pipeline when the
   *     selected provider is disabled or its call fails.
   */
  public ClusterService(
      final PlannerAgent plannerAgent,
      final CoderAgent coderAgent,
      final Critic1Agent critic1Agent,
      final Critic2Agent critic2Agent,
      final RagAgent ragAgent,
      final FastAgent fastAgent,
      final StrongAgent strongAgent,
      final McpToolProvider mcpTools,
      final LocalConfig localConfig,
      final ProtocolUtils protocolUtils,
      final ObjectMapper objectMapper,
      final BackendRegistry backendRegistry,
      final ProxyService proxyService,
      final PromptClassifier promptClassifier,
      final GroqService groqVerifier,
      final GeminiCloudService geminiService,
      final AnthropicCloudService anthropicCloudService,
      @Value("${cluster.routing.auto-upgrade:true}") final boolean autoUpgrade,
      @Value("${cluster.routing.verify-strong:true}") final boolean verifyStrong,
      @Value("${cluster.brainiac.provider:groq}") final String brainiacProvider) {
    this.plannerAgent = plannerAgent;
    this.coderAgent = coderAgent;
    this.critic1Agent = critic1Agent;
    this.critic2Agent = critic2Agent;
    this.ragAgent = ragAgent;
    this.fastAgent = fastAgent;
    this.strongAgent = strongAgent;
    this.mcpTools = mcpTools;
    this.localConfig = localConfig;
    this.protocolUtils = protocolUtils;
    this.objectMapper = objectMapper;
    this.backendRegistry = backendRegistry;
    this.proxyService = proxyService;
    this.promptClassifier = promptClassifier;
    this.groqVerifier = groqVerifier;
    this.geminiService = geminiService;
    this.anthropicCloudService = anthropicCloudService;
    this.autoUpgrade = autoUpgrade;
    this.verifyStrong = verifyStrong;
    this.brainiacProvider = brainiacProvider != null ? brainiacProvider.toLowerCase() : "groq";
  }

  // ── DispatchService ───────────────────────────────────────────────────────

  /**
   * Routes a prompt to the appropriate agent or backend.
   *
   * @param prompt the user prompt (already stripped of system-reminder noise)
   * @param modelHint optional model name from the request (may be {@code null})
   * @param sessionId optional session ID for memory continuity; a random UUID is used when {@code
   *     null}
   * @return the agent's or backend's text response
   */
  @Override
  public String dispatch(final String prompt, final String modelHint, final String sessionId) {
    final String sid = (sessionId != null) ? sessionId : UUID.randomUUID().toString();

    // ── Step 0: MCP tool detection ────────────────────────────────────────
    // Scorer sessions (Gemini complexity rubric) are excluded to avoid false positives.
    if (!sid.endsWith(":scorer")) {
      final Optional<String> confirmed = resolvePendingConfirmation(prompt, sid);
      if (confirmed.isPresent()) return confirmed.get();
      final String toolName = mcpTools.findMcpTool(prompt);
      if (toolName != null) {
        final Optional<String> toolResult = dispatchMcpTool(toolName, prompt, sid);
        if (toolResult.isPresent()) return toolResult.get();
      }
    }

    // ── Step 1: Short role aliases ────────────────────────────────────────
    if (modelHint != null) {
      final Optional<String> aliasResult = dispatchByAlias(modelHint, prompt, sid);
      if (aliasResult.isPresent()) return aliasResult.get();
    }

    // ── Step 2: Dynamic backend registry (includes FastAgent fallback) ───
    if (modelHint != null) {
      return dispatchByRegistry(modelHint, prompt, sid);
    }

    // ── Step 3: Default (no model hint) ──────────────────────────────────
    return dispatchToFastOrStrong(sid, prompt);
  }

  // ── Dispatch sub-steps ───────────────────────────────────────────────────

  private Optional<String> dispatchMcpTool(
      final String toolName, final String prompt, final String sid) {
    log.info("Dispatch: MCP tool='{}' session={}", toolName, sid);
    final ObjectNode args;
    try {
      // A web search for a follow-up ("who is famous for completing it?") searches with the
      // question it refers back to; other tools read their arguments from the prompt alone.
      final String argsText = WEB_SEARCH.equals(toolName) ? routingText(prompt, sid) : prompt;
      args = protocolUtils.buildToolArguments(objectMapper, mcpTools, toolName, argsText);
    } catch (MissingToolArgumentsException e) {
      log.info(
          "Dispatch: MCP tool='{}' missing required params {} session={}",
          toolName,
          e.missingParameters(),
          sid);
      return Optional.of(
          "This looks like a request to use the '"
              + toolName
              + "' tool, but I'm missing required information: "
              + String.join(", ", e.missingParameters())
              + ". Please include those details and I'll try again.");
    }

    if (requiresConfirmation(toolName)) {
      if (pendingToolCallStore != null) {
        pendingToolCallStore.put(sid, toolName, args);
      }
      log.info("Dispatch: MCP tool='{}' held for confirmation session={}", toolName, sid);
      return Optional.of(
          "I found a match for the '"
              + toolName
              + "' tool with these arguments:\n\n"
              + args.toPrettyString()
              + "\n\nReply \"yes\" to run it, or anything else to cancel.");
    }

    try {
      return Optional.of(executeMcpTool(toolName, args, sid, prompt));
    } catch (Exception e) {
      log.error("Dispatch: MCP tool='{}' failed: {}", toolName, e.getMessage(), e);
      return Optional.empty(); // fall through to normal routing
    }
  }

  /**
   * Calls the tool and turns its result into a response string — narrated by FastAgent unless it's
   * an image result, in which case a Markdown image tag pointing at the served URL is returned
   * directly so the client renders it inline (Spock's message renderer already runs Markdown
   * through {@code marked}/DOMPurify, so no client-side changes are needed for this). Shared by the
   * immediate-execute path in {@link #dispatchMcpTool} and the confirmed-later-execute path in
   * {@link #resolvePendingConfirmation}.
   *
   * @param question the user's prompt, given to the narrating model so it answers that question;
   *     {@code null} on the confirm-later path, where the current prompt is just "yes"
   */
  private String executeMcpTool(
      final String toolName, final ObjectNode args, final String sid, final String question)
      throws Exception {
    final var result = mcpTools.dispatchToolCall(toolName, args, sid);
    final String toolText = protocolUtils.extractTextFromToolResult(result);
    if (toolText.contains("Image generated successfully")) {
      String url = "";
      for (final String line : toolText.split("\n"))
        if (line.startsWith("URL:")) {
          url = line.substring(4).strip();
          break;
        }
      return url.isBlank() ? toolText : "![Generated image](" + url + ")\n\nDownload: " + url;
    }
    // Tool call succeeded — narrate the result; if narration fails, return raw tool text.
    log.info(
        "Dispatch: MCP tool='{}' narrating result ({} chars) session={}",
        toolName,
        toolText.length(),
        sid);
    final String narration = ProtocolUtils.narrationPrompt(question, toolText);
    try {
      return fastAgent.chat(sid, narration);
    } catch (Exception narrationEx) {
      log.warn(
          "Dispatch: MCP tool='{}' narration failed — returning raw result: {}",
          toolName,
          narrationEx.getMessage());
      return toolText;
    }
  }

  /**
   * Returns {@code true} if the named tool is a {@link ClusterToolDefinition} with {@link
   * ClusterToolDefinition#requiresConfirmation()} set. Unknown tools (not found, or not a {@code
   * ClusterToolDefinition}) default to {@code false} — this only ever tightens behavior for tools
   * the assembled catalog actually flagged.
   */
  private boolean requiresConfirmation(final String toolName) {
    return mcpTools.toolDefinitions().stream()
        .filter(t -> t.name().equalsIgnoreCase(toolName))
        .findFirst()
        .filter(ClusterToolDefinition.class::isInstance)
        .map(ClusterToolDefinition.class::cast)
        .map(ClusterToolDefinition::requiresConfirmation)
        .orElse(false);
  }

  /**
   * Resolves a pending MCP tool call awaiting confirmation for this session, if one exists.
   *
   * <p>Used only by the auto-execute keyword-dispatch path — clients with their own tool-approval
   * step (Claude Code's streaming synthetic {@code tool_use} path) never reach {@link
   * #dispatchMcpTool}, so they never accumulate a pending call here.
   *
   * @param prompt the current turn's prompt, checked for an affirmative reply
   * @param sid the session id
   * @return the resolved response if a pending call existed for this session; {@link
   *     Optional#empty()} otherwise, in which case the caller should continue handling {@code
   *     prompt} as a fresh message
   */
  private Optional<String> resolvePendingConfirmation(final String prompt, final String sid) {
    if (pendingToolCallStore == null) return Optional.empty();
    final Optional<PendingToolCallStore.PendingCall> pending = pendingToolCallStore.consume(sid);
    if (pending.isEmpty()) return Optional.empty();
    final PendingToolCallStore.PendingCall call = pending.get();
    if (!isAffirmativeReply(prompt)) {
      log.info("Dispatch: pending MCP tool='{}' cancelled session={}", call.toolName(), sid);
      return Optional.empty();
    }
    log.info("Dispatch: pending MCP tool='{}' confirmed session={}", call.toolName(), sid);
    try {
      return Optional.of(executeMcpTool(call.toolName(), call.args(), sid, null));
    } catch (Exception e) {
      log.error("Dispatch: confirmed MCP tool='{}' failed: {}", call.toolName(), e.getMessage(), e);
      return Optional.of("Sorry, running '" + call.toolName() + "' failed: " + e.getMessage());
    }
  }

  private static final Set<String> AFFIRMATIVE_REPLIES =
      Set.of(
          "yes",
          "y",
          "yep",
          "yeah",
          "yea",
          "confirm",
          "confirmed",
          "proceed",
          "go ahead",
          "do it",
          "ok",
          "okay",
          "sure");

  private static boolean isAffirmativeReply(final String prompt) {
    if (prompt == null) return false;
    final String normalized = prompt.strip().toLowerCase(Locale.ROOT).replaceAll("[.!]+$", "");
    return AFFIRMATIVE_REPLIES.contains(normalized);
  }

  private Optional<String> dispatchByAlias(
      final String modelHint, final String prompt, final String sid) {
    final Role role = SHORT_ALIASES.get(modelHint.toLowerCase());
    if (role == Role.AUTO) {
      final String category = classifyAuto(prompt, sid);
      log.info("Dispatch: auto → classifier='{}' session={}", category, sid);
      return Optional.of(routeByCategory(category, sid, prompt));
    }
    if (role == Role.FAST) {
      log.info("Dispatch: alias 'fast' → FastAgent session={}", sid);
      return Optional.of(fastAgent.chat(sid, prompt));
    }
    if (role != null) {
      log.info("Dispatch: alias '{}' → category='{}' session={}", modelHint, role.key(), sid);
      return Optional.of(routeByCategory(role.key(), sid, prompt));
    }
    // No alias → fall through to registry
    return Optional.empty();
  }

  private String dispatchByRegistry(final String modelHint, final String prompt, final String sid) {
    final List<BackendEntry> candidates = backendRegistry.resolve(modelHint);
    String imageOnlyNote = null;
    for (final BackendEntry backend : candidates) {
      try {
        log.info(
            "Dispatch: model='{}' → backend='{}' (role={}) session={}",
            modelHint,
            backend.id(),
            backend.role(),
            sid);
        return dispatchToBackend(backend, prompt, sid, modelHint);
      } catch (Exception e) {
        if (isImageOnlyError(e)) {
          // The model exists but doesn't support chat (e.g. x/flux2-klein:4b).
          // This is a user error, not a backend failure — don't mark unhealthy
          // and don't bother trying other backends that will return the same 400.
          log.warn(
              "Dispatch: model='{}' does not support chat — falling back to FastAgent with note",
              modelHint);
          imageOnlyNote =
              "\n\n---\n_Note: `"
                  + modelHint
                  + "` is an image-generation model"
                  + " and does not support chat. Please select a text model for conversation._";
          break;
        }
        log.warn(
            "Dispatch: backend='{}' failed for model='{}', trying next: {}",
            backend.id(),
            modelHint,
            e.getMessage());
        backendRegistry.markUnhealthy(backend.id());
      }
    }
    if (imageOnlyNote == null && !candidates.isEmpty()) {
      log.warn(
          "Dispatch: all backends for model='{}' failed — falling back to FastAgent", modelHint);
    } else if (imageOnlyNote == null) {
      log.debug(
          "Dispatch: model='{}' not in registry — routing to FastAgent session={}", modelHint, sid);
    }
    final String response = dispatchToFastOrStrong(sid, prompt);
    return imageOnlyNote != null ? response + imageOnlyNote : response;
  }

  // ── Cluster-specific routing ──────────────────────────────────────────────

  /**
   * Dispatches a prompt to the agent corresponding to a routing category.
   *
   * <p>Valid categories: {@code "plan"} → {@link PlannerAgent}, {@code "code"} → {@link
   * CoderAgent}, {@code "review"} → parallel {@link Critic1Agent} + {@link Critic2Agent}, {@code
   * "rag"} → {@link RagAgent}, any other value → {@link FastAgent}.
   *
   * @param category routing category string
   * @param sid session ID for agent memory
   * @param prompt the user prompt
   * @return the agent's response text
   */
  @Override
  public String routeByCategory(final String category, final String sid, final String prompt) {
    final Optional<String> handled = confirmationOrToolResult(sid, prompt);
    if (handled.isPresent()) return handled.get();
    log.info("Dispatch: category='{}' → {} session={}", category, agentLabel(category), sid);
    final long t = System.currentTimeMillis();
    final String result =
        switch (category) {
          case "code" -> ToolUtils.collectStream(coderAgent.code(sid, prompt));
          case "plan" -> plannerAgent.plan(sid, prompt);
          case "review" -> parallelCriticReview(sid, prompt);
          case "rag" -> ragAgent.answer(sid, prompt, searchParams(prompt, sid));
          case "brainiac" -> strongGenerate(sid, prompt);
          case "vision" ->
              throw new UnsupportedOperationException(
                  "The 'vision' model requires an image_url content block — call POST "
                      + "/v1/chat/completions with a multimodal message body, not a plain-text"
                      + " prompt.");
          case "groq" -> requireGroq(sid).generate(prompt, sid);
          case "gemini" -> requireGemini(sid).generate(prompt, sid);
          case "anthropic" -> requireAnthropicCloud(sid).generate(prompt, sid);
          default -> fastAgent.chat(sid, prompt);
        };
    log.info(
        "Dispatch: category='{}' completed in {}ms session={}",
        category,
        System.currentTimeMillis() - t,
        sid);
    return result;
  }

  /**
   * Streams the {@code rag} category from {@link RagAgent#answerStream}, handing each piece to
   * {@code onText} as the fast model writes it. Other categories (and a prompt answered by a
   * pending confirmation or an MCP tool) go through {@link #routeByCategory} and arrive as one
   * piece.
   *
   * @param category routing category string
   * @param sessionId session ID for agent memory (a random one when {@code null})
   * @param prompt the user prompt
   * @param onText receives each piece of the answer, in order
   */
  @Override
  public void streamByCategory(
      final String category,
      final String sessionId,
      final String prompt,
      final Consumer<String> onText) {
    final String sid = (sessionId != null) ? sessionId : UUID.randomUUID().toString();
    final boolean streamsRag = "rag".equals(category);
    final boolean streamsStrong = "brainiac".equals(category) && "local".equals(brainiacProvider);
    if (!streamsRag && !streamsStrong) {
      onText.accept(routeByCategory(category, sid, prompt));
      return;
    }
    final Optional<String> handled = confirmationOrToolResult(sid, prompt);
    if (handled.isPresent()) {
      onText.accept(handled.get());
      return;
    }
    final long t = System.currentTimeMillis();
    if (streamsRag) {
      log.info("Dispatch: category='rag' → RagAgent (streaming) session={}", sid);
      final CompletableFuture<Void> done = new CompletableFuture<>();
      ragAgent
          .answerStream(sid, prompt, searchParams(prompt, sid))
          .onPartialResponse(onText)
          .onCompleteResponse(r -> done.complete(null))
          .onError(done::completeExceptionally)
          .start();
      await(done, "RAG");
    } else {
      streamStrong(sid, prompt, onText);
    }
    log.info(
        "Dispatch: category='{}' completed in {}ms (streamed) session={}",
        category,
        System.currentTimeMillis() - t,
        sid);
  }

  /**
   * Streams a local StrongAgent (gpt-oss) answer as it is written, instead of the whole answer
   * after up to a minute. Verification can only judge a finished answer, so it runs afterwards: an
   * answer grounded in retrieved chunks or tool results skips it (see {@link #isGrounded}), and
   * otherwise any claims the verifier flags are appended as a short note rather than rewritten (the
   * text has already been shown).
   */
  private void streamStrong(final String sid, final String prompt, final Consumer<String> onText) {
    log.info("Dispatch: category='brainiac' → StrongAgent (streaming) session={}", sid);
    final StringBuilder answer = new StringBuilder();
    final List<Content> sources = new CopyOnWriteArrayList<>();
    final List<ToolExecution> tools = new CopyOnWriteArrayList<>();
    final CompletableFuture<Void> done = new CompletableFuture<>();
    strongAgent
        .chatStream(sid, prompt, searchParams(prompt, sid))
        .onRetrieved(sources::addAll)
        .onToolExecuted(tools::add)
        .onPartialResponse(
            text -> {
              answer.append(text);
              onText.accept(text);
            })
        .onCompleteResponse(r -> done.complete(null))
        .onError(done::completeExceptionally)
        .start();
    await(done, "brainiac");
    if (isGrounded(sid, sources, tools)) return;
    final String flagged = verifierFlags(sid, prompt, answer.toString());
    if (flagged != null) onText.accept("\n\n---\n**Verification notes:** " + flagged);
  }

  /**
   * Waits for a streamed answer to finish, turning a failure into an {@code IllegalStateException}.
   */
  private static void await(final CompletableFuture<Void> done, final String label) {
    try {
      done.get();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted while streaming the " + label + " answer", e);
    } catch (ExecutionException e) {
      throw new IllegalStateException(label + " answer failed: " + e.getCause().getMessage(), e);
    }
  }

  /**
   * Answers the prompt without an agent when it confirms a pending tool call or names an MCP tool
   * (directly or through recent context), recording the exchange to memory. Scorer sessions are
   * never tool-routed.
   */
  private Optional<String> confirmationOrToolResult(final String sid, final String prompt) {
    if (sid.endsWith(":scorer")) return Optional.empty();
    final Optional<String> confirmed = resolvePendingConfirmation(prompt, sid);
    if (confirmed.isPresent()) {
      recordToMemory(prompt, confirmed.get(), sid);
      return confirmed;
    }
    String toolName = mcpTools.findMcpTool(prompt);
    if (toolName == null) {
      toolName = findMcpToolInContext(prompt, sid);
    }
    if (toolName != null) {
      final Optional<String> toolResult = dispatchMcpTool(toolName, prompt, sid);
      if (toolResult.isPresent()) {
        recordToMemory(prompt, toolResult.get(), sid);
        return toolResult;
      }
    }
    return Optional.empty();
  }

  /**
   * Routes a request to an Ollama backend via its agent role, or to a cloud backend via {@link
   * ProxyService}.
   *
   * <p>For Ollama backends, the LangChain4j agent is only used when the client requested the
   * backend's primary model (i.e. the model the agent is wired to). Any other model on that backend
   * is forwarded directly via HTTP so that secondary models (e.g. an image model that lives on the
   * same machine) are not incorrectly routed through an unrelated specialist agent.
   */
  private String dispatchToBackend(
      final BackendEntry backend, final String prompt, final String sid, final String modelHint) {
    if (backend.type() != com.lantz.airouter.registry.BackendType.OLLAMA) {
      return proxyService.forward(prompt, backend, modelHint, sid);
    }
    // Only engage the LangChain4j agent when the requested model IS the one the agent is wired to.
    // For any other model on this backend, forward directly to Ollama.
    final boolean isPrimaryModel = modelHint != null && modelHint.equals(backend.defaultModel());
    if (isPrimaryModel) {
      return routeByCategory(backend.role(), sid, prompt);
    }
    return proxyService.forward(prompt, backend, modelHint, sid);
  }

  /**
   * Runs {@link Critic1Agent} (correctness) and {@link Critic2Agent} (design/security) concurrently
   * and merges their reports into a single Markdown string.
   *
   * <p>Total latency is bounded by the slower critic, not their sum.
   *
   * @param sessionId the session ID used for agent memory
   * @param code the code to review
   * @return a Markdown string with both critics' reports separated by a horizontal rule
   */
  public String parallelCriticReview(final String sessionId, final String code) {
    final CompletableFuture<String> c1 =
        CompletableFuture.supplyAsync(
            () -> ToolUtils.collectStream(critic1Agent.review(sessionId, code)));
    final CompletableFuture<String> c2 =
        CompletableFuture.supplyAsync(
            () -> ToolUtils.collectStream(critic2Agent.review(sessionId, code)));
    return """
                ## Critic 1 — Correctness & Bug Review

                %s

                ---

                ## Critic 2 — Design Quality & Security Review

                %s
                """
        .formatted(c1.join(), c2.join());
  }

  // ── Accessors ─────────────────────────────────────────────────────────────

  /**
   * Returns the specialist routing category for a model hint, or {@code null} if the hint should
   * fall through to FastAgent.
   *
   * <p>Checks the static {@link #SHORT_ALIASES} map. {@code "auto"}, {@code "fast"}, and any
   * unrecognised model name — including Claude model names used by Claude Code for
   * self-identification — return {@code null}, routing to FastAgent.
   *
   * <p>Used by {@link com.lantz.protocol.anthropic.AnthropicService} and {@link
   * com.lantz.protocol.openai.OpenAiService} to decide whether to dispatch a streaming request
   * synchronously (specialist) or via a live Ollama stream (fast).
   *
   * @param modelHint the model name from the request (may be {@code null})
   * @return a specialist category ({@code "plan"}, {@code "code"}, {@code "review"}, {@code
   *     "rag"}), or {@code null} for the fast path
   */
  @Override
  public String resolveSpecialistCategory(final String modelHint) {
    if (modelHint == null) return null;
    final Role role = SHORT_ALIASES.get(modelHint.toLowerCase());
    if (role == null || role == Role.FAST) return null;
    // AUTO triggers classifier at dispatch time — treat as non-specialist here
    // so the streaming path falls through to the Ollama fast stream correctly.
    if (role == Role.AUTO) return null;
    return role.key();
  }

  /**
   * Resolves the route for a streaming request. {@code auto} runs the classifier (and the RAG
   * probe), like non-streaming {@code auto}: a {@code fast} result returns {@code null} so the
   * caller streams live from the fast model, anything else names the specialist to run. Every other
   * hint resolves as {@link #resolveSpecialistCategory}.
   *
   * @param modelHint the model name from the request (may be {@code null})
   * @param prompt the user prompt
   * @return the specialist category, or {@code null} for the live fast stream
   */
  @Override
  public String resolveStreamingCategory(final String modelHint, final String prompt) {
    return resolveStreamingCategory(modelHint, prompt, null);
  }

  /**
   * {@inheritDoc}
   *
   * <p>With a session, a follow-up is classified and probed together with the question it refers
   * back to (see {@link FollowUp}).
   */
  @Override
  public String resolveStreamingCategory(
      final String modelHint, final String prompt, final String sessionId) {
    if (modelHint != null && SHORT_ALIASES.get(modelHint.toLowerCase()) == Role.AUTO) {
      final String category = classifyAuto(prompt, sessionId);
      log.info("Dispatch: streaming auto → classifier='{}'", category);
      return "fast".equals(category) ? null : category;
    }
    return resolveSpecialistCategory(modelHint);
  }

  /**
   * Replaces the session's chat memory with the turns the client sent. All agents share one memory
   * per session, so RAG, brainiac and the other routes then answer with the same conversation the
   * live fast stream sees. Before 2026-11-07 a turn answered by the fast stream never reached any
   * agent's memory, so a brainiac follow-up asked "whose JPA course?". The client's copy is the
   * full record, so it replaces whatever the session held (including RAG questions stored with
   * their retrieved chunks attached). Only the most recent {@link #CLIENT_HISTORY_LIMIT} messages
   * are kept.
   */
  @Override
  public void useClientHistory(final String sessionId, final List<ChatTurn> turns) {
    if (sessionMemoryStore == null || sessionId == null || turns == null) return;
    if (turns.isEmpty()) {
      // A new conversation: drop whatever an earlier one that opened the same way left behind.
      sessionMemoryStore.deleteMessages(sessionId);
      log.info("Memory: new conversation — cleared session={}", sessionId);
      return;
    }
    final List<ChatMessage> messages = new java.util.ArrayList<>();
    for (final ChatTurn turn :
        turns.subList(Math.max(0, turns.size() - CLIENT_HISTORY_LIMIT), turns.size())) {
      messages.add(
          "assistant".equals(turn.role())
              ? AiMessage.from(turn.text())
              : UserMessage.from(turn.text()));
    }
    sessionMemoryStore.updateMessages(sessionId, messages);
    log.info("Memory: loaded {} client turn(s) into session={}", messages.size(), sessionId);
  }

  /** Most recent client messages {@link #useClientHistory} keeps (20 exchanges). */
  static final int CLIENT_HISTORY_LIMIT = 40;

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
  @Override
  public Optional<String> fastStreamModel(final String modelHint) {
    if (modelHint == null || modelHint.isBlank()) return Optional.empty();
    final Role role = SHORT_ALIASES.get(modelHint.toLowerCase());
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
  @Override
  public boolean isKnownModel(final String modelHint) {
    if (modelHint == null || modelHint.isBlank()) return false;
    return SHORT_ALIASES.containsKey(modelHint.toLowerCase())
        || !backendRegistry.resolve(modelHint).isEmpty();
  }

  /**
   * Returns the short role-alias map (static constant, read-only).
   *
   * @return map of model-name alias → routing role
   */
  public Map<String, Role> getShortAliases() {
    return SHORT_ALIASES;
  }

  /**
   * Delegates to {@link McpToolProvider#findMcpTool(String)}.
   *
   * @param prompt the user prompt to match against tool predicates
   * @return the matching tool name, or {@code null} if no tool matches
   * @see McpToolProvider#findMcpTool(String)
   */
  @Override
  public String findMcpTool(final String prompt) {
    return mcpTools.findMcpTool(prompt);
  }

  /**
   * Delegates to {@link McpToolProvider#mcpServerName()}.
   *
   * @return the MCP server name advertised in the {@code initialize} handshake
   * @see McpToolProvider#mcpServerName()
   */
  @Override
  public String getMcpServerName() {
    return mcpTools.mcpServerName();
  }

  /**
   * Returns the {@link McpToolProvider} backing the MCP tool catalogue.
   *
   * @return the MCP tool provider
   */
  @Override
  public McpToolProvider getMcpTools() {
    return mcpTools;
  }

  // ── Private helpers ───────────────────────────────────────────────────────

  /**
   * Classifies a prompt for {@code auto} routing, resolving the classifier's {@code probe} (a
   * factual question) to {@code rag} when the knowledge base has a close match and {@code fast}
   * otherwise.
   */
  private String classifyAuto(final String prompt, final String sid) {
    final String text = routingText(prompt, sid);
    final boolean joined = !text.equals(prompt);
    if (joined) {
      log.info("Dispatch: follow-up — routing with the previous question session={}", sid);
    }
    final String category = promptClassifier.classify(text);
    final String search = joined ? searchText(prompt, sid) : text;
    if ("probe".equals(category)) return probe(search) ? "rag" : "fast";
    // A follow-up that matches no signal even with its previous question ("provide me a more
    // detailed contents of the course") would only reach brainiac by default; when the knowledge
    // base covers it, RAG answers in seconds instead of a web-searching brainiac in a minute.
    if (joined && "brainiac".equals(category) && promptClassifier.isFallback(text)) {
      return probe(search) ? "rag" : "brainiac";
    }
    return category;
  }

  private boolean probe(final String text) {
    return ragProbe != null && ragProbe.hasRelevantDocuments(text);
  }

  /**
   * Returns the text to route a prompt by: a follow-up joined to the session's previous question
   * (see {@link FollowUp}), anything else unchanged.
   */
  private String routingText(final String prompt, final String sid) {
    if (sessionMemoryStore == null || sid == null) return prompt;
    final List<ChatMessage> history = sessionMemoryStore.getMessages(sid);
    if (FollowUp.isFollowUp(prompt)) return FollowUp.contextual(prompt, history);
    // In a conversation, a prompt that matches no routing signal is usually a continuation too.
    return promptClassifier.isFallback(prompt) ? FollowUp.withPrevious(prompt, history) : prompt;
  }

  /**
   * Per-call agent parameters carrying the knowledge-base query when it differs from the prompt (a
   * follow-up or continuation joined to its previous question), so retrieval searches for what the
   * conversation is about rather than "the course" alone.
   */
  private InvocationParameters searchParams(final String prompt, final String sid) {
    final InvocationParameters params = new InvocationParameters();
    final String text = searchText(prompt, sid);
    if (!text.equals(prompt)) params.put(FollowUp.SEARCH_TEXT, text);
    return params;
  }

  /**
   * The knowledge-base query for a prompt: for a follow-up or continuation, its previous question
   * plus the opening of the answer to it (which often names the subject) plus the prompt; for "what
   * does &lt;source&gt; say about &lt;topic&gt;", just the topic; anything else unchanged. Routing
   * keeps using {@link #routingText}, without the answer, so wording in an answer can't pick the
   * route.
   */
  private String searchText(final String prompt, final String sid) {
    if (!routingText(prompt, sid).equals(prompt)) {
      return FollowUp.withPreviousExchange(prompt, sessionMemoryStore.getMessages(sid));
    }
    final String topic = PromptClassifier.sourceTopic(prompt);
    return topic != null ? topic : prompt;
  }

  /**
   * Routes to FastAgent or upgrades to StrongAgent based on prompt complexity. Only upgrades when
   * {@code cluster.routing.auto-upgrade=true}.
   */
  private String dispatchToFastOrStrong(final String sid, final String prompt) {
    if (autoUpgrade) {
      final String category = classifyAuto(prompt, sid);
      if ("brainiac".equals(category)) {
        log.info("Dispatch: auto-upgrade → StrongAgent (classifier='brainiac') session={}", sid);
        return strongGenerate(sid, prompt);
      }
      if (!"fast".equals(category)) {
        // classifier picked a specialist (code/plan/review/rag) — honour it
        log.info("Dispatch: auto-upgrade → category='{}' session={}", category, sid);
        return routeByCategory(category, sid, prompt);
      }
    }
    log.info("Dispatch: → FastAgent ({}) session={}", localConfig.getDefaultModelName(), sid);
    return fastAgent.chat(sid, prompt);
  }

  /**
   * Generates a strong ("brainiac") response using whichever provider {@code
   * cluster.brainiac.provider} selects — {@code "groq"} (default), {@code "gemini"}, {@code
   * "anthropic"}, or {@code "local"}. A configured cloud provider is used as a full replacement (no
   * separate verification pass — Groq/Gemini/Anthropic are already stronger or differently-grounded
   * than local Qwen). Falls back to the local StrongAgent + verification pipeline when the selected
   * provider is disabled or its call fails.
   */
  private String strongGenerate(final String sid, final String prompt) {
    return switch (brainiacProvider) {
      case "gemini" ->
          generateViaCloud(
              "Gemini",
              geminiService != null && geminiService.isEnabled(),
              () -> geminiService.generate(prompt, sid),
              sid,
              prompt);
      case "anthropic" ->
          generateViaCloud(
              "Anthropic",
              anthropicCloudService != null && anthropicCloudService.isEnabled(),
              () -> anthropicCloudService.generate(prompt, sid),
              sid,
              prompt);
      case "local" -> localStrong(sid, prompt);
      default ->
          generateViaCloud(
              "Groq",
              groqVerifier != null && groqVerifier.isEnabled(),
              () -> groqVerifier.generate(prompt, sid),
              sid,
              prompt);
    };
  }

  /**
   * Tries a cloud "brainiac" provider when enabled, falling back to the local StrongAgent +
   * verification pipeline if the provider is disabled or the call throws.
   */
  private String generateViaCloud(
      final String label,
      final boolean enabled,
      final java.util.function.Supplier<String> call,
      final String sid,
      final String prompt) {
    if (enabled) {
      log.info("StrongGenerate: using {} session={}", label, sid);
      try {
        return call.get();
      } catch (Exception e) {
        log.warn(
            "StrongGenerate: {} failed session={} — falling back to local StrongAgent",
            label,
            sid,
            e);
      }
    }
    return localStrong(sid, prompt);
  }

  /**
   * Answers with the local StrongAgent. The verification pass (a critic check, plus a rewrite when
   * it flags something: about 16 s) is skipped when the answer is grounded in retrieved chunks or
   * tool results — the verifier only sees the question and the answer, so it can't check those, and
   * second-guessing a fetched course outline from the critic's own knowledge only adds time.
   */
  private String localStrong(final String sid, final String prompt) {
    final Result<String> result = strongAgent.chat(sid, prompt, searchParams(prompt, sid));
    if (isGrounded(sid, result.sources(), result.toolExecutions())) return result.content();
    return applyVerification(sid, prompt, result.content());
  }

  /**
   * Returns whether a StrongAgent answer drew on retrieved knowledge-base chunks or a tool call
   * that succeeded, logging the skip of the verification pass when it did.
   */
  private boolean isGrounded(
      final String sid, final List<Content> sources, final List<ToolExecution> tools) {
    final int chunks = sources == null ? 0 : sources.size();
    final long toolsOk = tools == null ? 0 : tools.stream().filter(e -> !e.hasFailed()).count();
    final boolean grounded = verifyStrong && (chunks > 0 || toolsOk > 0);
    if (grounded) {
      log.info(
          "Verification: skipped — answer grounded in {} chunk(s) and {} tool result(s) session={}",
          chunks,
          toolsOk,
          sid);
    }
    return grounded;
  }

  /**
   * Runs only the verifier's check (no rewrite) on a streamed StrongAgent answer, returning the
   * flagged claims, or {@code null} when it verified, verification is off, or the check failed.
   */
  private String verifierFlags(final String sid, final String prompt, final String response) {
    if (!verifyStrong) return null;
    final boolean useGroq = groqVerifier != null && groqVerifier.isEnabled();
    log.info("Verification: starting {} pass session={}", useGroq ? "Groq" : "critic1", sid);
    final String verifyPrompt =
        "Question asked:\n" + prompt + "\n\nResponse to verify:\n" + response;
    try {
      final String verdict =
          useGroq
              ? groqVerifier.verify(verifyPrompt)
              : critic1Agent.verify(sid + ":verify", verifyPrompt);
      if (verdict == null || verdict.isBlank() || "VERIFIED".equalsIgnoreCase(verdict.strip())) {
        log.info("Verification: VERIFIED session={}", sid);
        return null;
      }
      log.info("Verification: flagged claims session={} — appended as a note", sid);
      return verdict.strip();
    } catch (Exception e) {
      log.warn("Verification: verify pass failed session={} — no note", sid, e);
      return null;
    }
  }

  private GroqService requireGroq(final String sid) {
    if (groqVerifier == null || !groqVerifier.isEnabled()) {
      log.warn("Dispatch: 'groq' model requested but disabled session={}", sid);
      throw new IllegalStateException(
          "The 'groq' model requires GROQ_API_KEY to be configured on the router.");
    }
    return groqVerifier;
  }

  private GeminiCloudService requireGemini(final String sid) {
    if (geminiService == null || !geminiService.isEnabled()) {
      log.warn("Dispatch: 'gemini' model requested but disabled session={}", sid);
      throw new IllegalStateException(
          "The 'gemini' model requires GEMINI_API_KEY to be configured on the router.");
    }
    return geminiService;
  }

  private AnthropicCloudService requireAnthropicCloud(final String sid) {
    if (anthropicCloudService == null || !anthropicCloudService.isEnabled()) {
      log.warn("Dispatch: 'anthropic' model requested but disabled session={}", sid);
      throw new IllegalStateException(
          "The 'anthropic' model requires ANTHROPIC_API_KEY to be configured on the router.");
    }
    return anthropicCloudService;
  }

  /**
   * Runs a lightweight verification pass on a StrongAgent response when {@code verifyStrong} is
   * enabled. Calls FastAgent on an isolated session so the verification prompt never pollutes the
   * user's conversation memory. If the verifier finds no issues it returns "VERIFIED" and the
   * original response is returned unchanged; otherwise a brief caveat is appended.
   */
  private String applyVerification(final String sid, final String prompt, final String response) {
    if (!verifyStrong) {
      return response;
    }
    final String verifySid = sid + ":verify";
    final boolean useGroq = groqVerifier != null && groqVerifier.isEnabled();
    log.info("Verification: starting {} pass session={}", useGroq ? "Groq" : "critic1", sid);
    final String verifyPrompt =
        "Question asked:\n" + prompt + "\n\nResponse to verify:\n" + response;
    try {
      final String verdict =
          useGroq
              ? groqVerifier.verify(verifyPrompt)
              : critic1Agent.verify(verifySid, verifyPrompt);
      if (verdict == null || verdict.isBlank() || "VERIFIED".equalsIgnoreCase(verdict.strip())) {
        log.info("Verification: VERIFIED session={}", sid);
        return response;
      }
      log.info(
          "Verification: flagged claims session={} — correcting via {}",
          sid,
          useGroq ? "Groq" : "critic1");
      final String correctionPrompt =
          "Original question:\n"
              + prompt
              + "\n\nOriginal response:\n"
              + response
              + "\n\nFlagged claims to fix or qualify:\n"
              + verdict.strip();
      try {
        final String corrected =
            useGroq
                ? groqVerifier.correct(correctionPrompt)
                : critic1Agent.correct(verifySid + ":correct", correctionPrompt);
        if (corrected == null || corrected.isBlank()) {
          log.warn("Verification: correction returned empty — using original session={}", sid);
          return response;
        }
        log.info("Verification: correction applied session={}", sid);
        return corrected;
      } catch (Exception ce) {
        log.warn("Verification: correction failed session={} — using original", sid, ce);
        return response;
      }
    } catch (Exception e) {
      log.warn("Verification: verify pass failed session={} — returning original", sid, e);
      return response;
    }
  }

  private static boolean isImageOnlyError(final Exception e) {
    final String msg = e.getMessage();
    return msg != null && msg.contains("does not support chat");
  }

  private String agentLabel(final String category) {
    return switch (category) {
      case "plan" -> "PlannerAgent";
      case "code" -> "CoderAgent";
      case "review" -> "Critic1+2 (parallel)";
      case "rag" -> "RagAgent";
      case "brainiac" -> "StrongAgent (via " + brainiacProvider + ")";
      case "vision" -> "Vision (raw passthrough)";
      case "groq" -> "GroqService (direct)";
      case "gemini" -> "GeminiCloudService (direct)";
      case "anthropic" -> "AnthropicCloudService (direct)";
      default -> "FastAgent";
    };
  }

  /**
   * Handles {@code model="vision"} (or its alias) as a raw multimodal passthrough: the full request
   * body — including {@code image_url} content blocks — is forwarded verbatim to the configured
   * vision backend's native OpenAI-compatible endpoint, bypassing the text-only {@link #dispatch}
   * pipeline entirely. See {@link Role#VISION}.
   *
   * @param requestBody the full, unmodified OpenAI-format request body
   * @param modelHint optional model or alias from the request (may be {@code null})
   * @return the vision backend's raw response, or {@link Optional#empty()} if {@code modelHint}
   *     doesn't resolve to the vision role or no healthy vision backend is configured
   */
  @Override
  public Optional<com.fasterxml.jackson.databind.JsonNode> tryRawMultimodalPassthrough(
      final com.fasterxml.jackson.databind.JsonNode requestBody, final String modelHint) {
    if (modelHint == null || SHORT_ALIASES.get(modelHint.toLowerCase()) != Role.VISION) {
      return Optional.empty();
    }
    return backendRegistry
        .findByRole(Role.VISION.key())
        .map(backend -> proxyService.forwardRawOpenAi(requestBody, backend));
  }

  @Override
  public void recordToMemory(
      final String userMessage, final String assistantMessage, final String sessionId) {
    if (sessionMemoryStore == null || sessionId == null) return;
    final List<ChatMessage> history = sessionMemoryStore.getMessages(sessionId);
    final List<ChatMessage> updated = new java.util.ArrayList<>(history);
    updated.add(UserMessage.from(userMessage));
    updated.add(AiMessage.from(assistantMessage));
    sessionMemoryStore.updateMessages(sessionId, updated);
    log.info("Memory: recorded tool exchange to session={}", sessionId);
  }

  /**
   * Tries to match an MCP tool using conversation context when the bare prompt has no tool
   * keywords. Prepends the most recent user turn from session history to the current prompt and
   * re-runs tool detection — covers follow-up questions like "what about in Tampa?" after a prior
   * weather exchange.
   */
  private String findMcpToolInContext(final String prompt, final String sid) {
    if (sessionMemoryStore == null) return null;
    final List<ChatMessage> history = sessionMemoryStore.getMessages(sid);
    for (int i = history.size() - 1; i >= 0; i--) {
      final ChatMessage msg = history.get(i);
      if (msg.type() == ChatMessageType.USER) {
        final String priorText = ((UserMessage) msg).singleText();
        final String contextPrompt = priorText + "\n" + prompt;
        final String toolName = mcpTools.findMcpTool(contextPrompt);
        if (toolName != null) {
          log.info(
              "Dispatch: MCP tool='{}' matched via context (prior user turn) session={}",
              toolName,
              sid);
          return toolName;
        }
        break;
      }
    }
    return null;
  }
}
