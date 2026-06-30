package com.lantz.airouter.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lantz.airouter.agents.*;
import com.lantz.airouter.classifier.PromptClassifier;
import com.lantz.airouter.memory.SessionMemoryStore;
import com.lantz.airouter.provider.ProxyService;
import com.lantz.airouter.registry.BackendEntry;
import com.lantz.airouter.registry.BackendRegistry;
import com.lantz.airouter.utils.ToolUtils;
import com.lantz.mcpserver.config.McpToolProvider;
import com.lantz.protocol.interfaces.DispatchService;
import com.lantz.protocol.interfaces.LocalConfig;
import com.lantz.protocol.utils.ProtocolUtils;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ChatMessageType;
import dev.langchain4j.data.message.UserMessage;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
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
 *   <li><b>Short role aliases</b> — seven static entries ({@code planner}, {@code coder}, {@code
 *       critic}, {@code review}, {@code rag}, {@code fast}, {@code auto}) that map directly to a
 *       specialist agent. Claude Code model names ({@code claude-sonnet-4-6}, etc.) are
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

  /**
   * Static role-alias map. These seven entries are the only hard-coded model name mappings in the
   * system. Every other model name is resolved dynamically by {@link BackendRegistry}.
   */
  private static final Map<String, Role> SHORT_ALIASES =
      Map.of(
          "planner", Role.PLAN,
          "coder", Role.CODE,
          "critic", Role.REVIEW,
          "review", Role.REVIEW,
          "rag", Role.RAG,
          "documents", Role.RAG,
          "brainiac", Role.STRONG,
          "fast", Role.FAST,
          "vision", Role.VISION,
          "auto", Role.AUTO);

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

  @Autowired(required = false)
  private SessionMemoryStore sessionMemoryStore;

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
   * @param autoUpgrade when {@code true} ({@code cluster.routing.auto-upgrade}, default {@code
   *     true}), the default/{@code auto} route consults the {@link PromptClassifier} and upgrades
   *     to {@code StrongAgent} or another specialist instead of always using FastAgent
   * @param verifyStrong when {@code true} ({@code cluster.routing.verify-strong}, default {@code
   *     true}), StrongAgent responses are passed to a fast verification pass that flags uncertain
   *     claims and appends a caveat when any are found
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
      @Value("${cluster.routing.auto-upgrade:true}") final boolean autoUpgrade,
      @Value("${cluster.routing.verify-strong:true}") final boolean verifyStrong) {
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
    this.autoUpgrade = autoUpgrade;
    this.verifyStrong = verifyStrong;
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
    try {
      final ObjectNode args =
          protocolUtils.buildToolArguments(objectMapper, mcpTools, toolName, prompt);
      final var result = mcpTools.dispatchToolCall(toolName, args, sid);
      final String toolText = protocolUtils.extractTextFromToolResult(result);
      if (toolText.contains("Image generated successfully")) {
        String url = "";
        for (final String line : toolText.split("\n"))
          if (line.startsWith("URL:")) {
            url = line.substring(4).strip();
            break;
          }
        return Optional.of(
            url.isBlank() ? toolText : "Image generated successfully.\nView it at: " + url);
      }
      // Tool call succeeded — narrate the result; if narration fails, return raw tool text.
      log.info(
          "Dispatch: MCP tool='{}' narrating result ({} chars) session={}",
          toolName,
          toolText.length(),
          sid);
      final String narration =
          "The following information was retrieved:\n\n"
              + toolText
              + "\n\nPlease provide a concise, conversational response based on this data.";
      try {
        return Optional.of(fastAgent.chat(sid, narration));
      } catch (Exception narrationEx) {
        log.warn(
            "Dispatch: MCP tool='{}' narration failed — returning raw result: {}",
            toolName,
            narrationEx.getMessage());
        return Optional.of(toolText);
      }
    } catch (Exception e) {
      log.error("Dispatch: MCP tool='{}' failed: {}", toolName, e.getMessage(), e);
      return Optional.empty(); // fall through to normal routing
    }
  }

  private Optional<String> dispatchByAlias(
      final String modelHint, final String prompt, final String sid) {
    final Role role = SHORT_ALIASES.get(modelHint.toLowerCase());
    if (role == Role.AUTO) {
      final String category = promptClassifier.classify(prompt);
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
    if (!sid.endsWith(":scorer")) {
      String toolName = mcpTools.findMcpTool(prompt);
      if (toolName == null) {
        toolName = findMcpToolInContext(prompt, sid);
      }
      if (toolName != null) {
        final Optional<String> toolResult = dispatchMcpTool(toolName, prompt, sid);
        if (toolResult.isPresent()) {
          recordToMemory(prompt, toolResult.get(), sid);
          return toolResult.get();
        }
      }
    }
    log.info("Dispatch: category='{}' → {} session={}", category, agentLabel(category), sid);
    final long t = System.currentTimeMillis();
    final String result =
        switch (category) {
          case "code" -> ToolUtils.collectStream(coderAgent.code(sid, prompt));
          case "plan" -> plannerAgent.plan(sid, prompt);
          case "review" -> parallelCriticReview(sid, prompt);
          case "rag" -> ragAgent.answer(sid, prompt);
          case "brainiac" -> strongGenerate(sid, prompt);
          case "vision" ->
              throw new UnsupportedOperationException(
                  "The 'vision' model requires an image_url content block — call POST "
                      + "/v1/chat/completions with a multimodal message body, not a plain-text"
                      + " prompt.");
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
   * Routes to FastAgent or upgrades to StrongAgent based on prompt complexity. Only upgrades when
   * {@code cluster.routing.auto-upgrade=true}.
   */
  private String dispatchToFastOrStrong(final String sid, final String prompt) {
    if (autoUpgrade) {
      final String category = promptClassifier.classify(prompt);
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
   * Generates a strong response. When Groq is enabled, delegates directly to Groq (Llama 3.3 70B) —
   * no local verification pass needed since Llama has better factual grounding than Qwen. Falls
   * back to the local StrongAgent + verification pipeline when Groq is unavailable.
   */
  private String strongGenerate(final String sid, final String prompt) {
    if (groqVerifier != null && groqVerifier.isEnabled()) {
      log.info("StrongGenerate: using Groq session={}", sid);
      try {
        return groqVerifier.generate(prompt, sid);
      } catch (Exception e) {
        log.warn(
            "StrongGenerate: Groq failed session={} — falling back to local StrongAgent", sid, e);
      }
    }
    return applyVerification(sid, prompt, strongAgent.chat(sid, prompt));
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
      case "brainiac" -> "StrongAgent";
      case "vision" -> "Vision (raw passthrough)";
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
