package com.lantz.protocol.anthropic;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lantz.airouter.service.ClusterService;
import com.lantz.mcpserver.pojo.ToolDefinition;
import com.lantz.protocol.interfaces.LocalConfig;
import com.lantz.protocol.utils.FormatAdapter;
import com.lantz.protocol.utils.ProtocolUtils;
import com.lantz.protocol.utils.SessionIdExtractor;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * Business logic for the Anthropic Messages API wire format.
 *
 * <p>Handles streaming and non-streaming responses, MCP {@code tool_use} detection and
 * deduplication, tool-result narration, and all Anthropic SSE event formatting.
 *
 * <p>{@link AnthropicController} is a thin HTTP delegate that maps {@code POST /v1/messages} and
 * calls {@link #handleMessages}.
 */
@Service
public class AnthropicService {

  private static final Logger log = LoggerFactory.getLogger(AnthropicService.class);

  private final ClusterService dispatch;
  private final FormatAdapter adapter;
  private final SessionIdExtractor sessionIdExtractor;
  private final AnthropicUtils utils;
  private final ProtocolUtils protocolUtils;
  private final LocalConfig localConfig;
  private final ObjectMapper mapper = new ObjectMapper();

  /**
   * Tracks recently-emitted tool_use blocks to deduplicate concurrent requests.
   *
   * <p>Claude Code routinely sends two parallel /v1/messages requests for the same prompt. Both
   * must return the <em>same</em> {@code tool_use} block with the <em>same</em> {@code tool_id}.
   * Claude Code deduplicates by {@code tool_id} and only calls the MCP server once. A different
   * {@code stop_reason} on the duplicate would suppress the tool call entirely.
   *
   * <p>Key: {@code sessionId + ":" + toolName}.<br>
   * Value: a {@link PendingToolUse} carrying the timestamp and the {@code tool_id} emitted to the
   * first request. Entries older than {@link #TOOL_USE_DEDUP_WINDOW_MS} are evicted lazily.
   */
  private record PendingToolUse(long timestamp, String toolId) {}

  private final java.util.concurrent.ConcurrentHashMap<String, PendingToolUse> recentToolUses =
      new java.util.concurrent.ConcurrentHashMap<>();
  private static final long TOOL_USE_DEDUP_WINDOW_MS = 30_000;

  /**
   * Deduplicates parallel specialist (strong, plan, code, etc.) requests.
   *
   * <p>Claude Code routinely sends two parallel /v1/messages requests for the same prompt. For the
   * streaming fast path this is harmless — both get independent Ollama streams. For the specialist
   * path ({@link #routeByCategory}), both requests would call the same {@code @AiService} with the
   * same session ID, causing each turn's user and AI messages to be appended twice to the
   * LangChain4j {@code ChatMemory}. With a 6-message window, the duplicates halve the effective
   * context depth and produce incoherent conversation history.
   *
   * <p>Key: {@code sid + ":" + category + ":" + promptHash}. Value: the response text with its
   * timestamp. The second parallel request returns the cached response without calling the agent.
   * Entries are evicted lazily after {@link #SPECIALIST_DEDUP_WINDOW_MS}.
   */
  private record PendingSpecialistResponse(
      long timestamp, java.util.concurrent.CompletableFuture<String> future) {}

  private final java.util.concurrent.ConcurrentHashMap<String, PendingSpecialistResponse>
      recentSpecialistResponses = new java.util.concurrent.ConcurrentHashMap<>();
  private static final long SPECIALIST_DEDUP_WINDOW_MS = 3_000;

  /**
   * Creates an {@code AnthropicService} with all required collaborators injected by Spring.
   *
   * @param dispatch the cluster router
   * @param protocolUtils SSE/streaming helpers
   * @param localConfig deployment-specific configuration
   * @param adapter wire-format translation utility
   * @param sessionIdExtractor per-client session ID strategy
   * @param utils Anthropic-specific prompt parsing helpers
   */
  public AnthropicService(
      ClusterService dispatch,
      ProtocolUtils protocolUtils,
      LocalConfig localConfig,
      FormatAdapter adapter,
      SessionIdExtractor sessionIdExtractor,
      AnthropicUtils utils) {
    this.dispatch = dispatch;
    this.adapter = adapter;
    this.sessionIdExtractor = sessionIdExtractor;
    this.utils = utils;
    this.protocolUtils = protocolUtils;
    this.localConfig = localConfig;
  }

  // ── Entry point ───────────────────────────────────────────────────────────

  /**
   * Handles {@code POST /v1/messages}.
   *
   * <p>Processing order:
   *
   * <ol>
   *   <li><strong>Tool-result follow-up</strong> — if the body contains a {@code tool_result}
   *       content block (Claude Code's response to a prior {@code tool_use}), the result text is
   *       narrated through the fast model and returned as a final assistant turn.
   *   <li><strong>MCP tool detection</strong> — if the sanitised prompt matches a tool predicate, a
   *       synthetic {@code tool_use} SSE sequence is emitted and the tool ID is recorded in the
   *       dedup map to ensure both parallel Claude Code requests return the same {@code tool_id}.
   *   <li><strong>Streaming specialist dispatch</strong> — if {@code stream=true} and the model
   *       maps to a specialist category, the synchronous agent result is wrapped as a single SSE
   *       text event sequence.
   *   <li><strong>Streaming Ollama pass-through</strong> — all other streaming requests are proxied
   *       token-by-token from the Ollama {@code /api/chat} stream.
   *   <li><strong>Non-streaming</strong> — dispatches synchronously and returns an Anthropic
   *       messages response wrapped in a {@link ResponseEntity}.
   * </ol>
   *
   * @param body the parsed JSON request body
   * @param req the incoming HTTP request (used for session ID and API-key extraction)
   * @return a {@link ResponseEntity} for non-streaming, or an {@link SseEmitter} for streaming
   */
  public Object handleMessages(JsonNode body, HttpServletRequest req) {
    String model = stripClaudePrefix(adapter.extractModel(body));
    String apiKey = req.getHeader("x-api-key");
    String sessionId = sessionIdExtractor.extract(req, null, apiKey);
    boolean stream = body.path("stream").asBoolean(false);

    // ── tool_result follow-up ─────────────────────────────────────────────
    String toolResult = utils.extractToolResultText(body);
    if (toolResult != null) {
      String toolUseId = extractToolUseId(body);
      if (toolUseId != null) {
        String resultDedupKey = sessionId + ":result:" + toolUseId;
        long now = System.currentTimeMillis();
        PendingToolUse existing = recentToolUses.get(resultDedupKey);
        if (existing != null && now - existing.timestamp() < TOOL_USE_DEDUP_WINDOW_MS) {
          log.info(
              "AnthropicService: dedup — suppressing duplicate tool_result for id={}", toolUseId);
          return sseEmitter(out -> emitEmptyMessage(msgId(), display(model), out));
        }
        recentToolUses.put(resultDedupKey, new PendingToolUse(now, toolUseId));
      }

      if (needsNarration(body)) {
        String originalQuestion = extractMostRecentUserQuestion(body);
        if (originalQuestion != null) {
          String stripped = originalQuestion.replaceFirst("(?i)^Use [\\w_]+:\\s*", "").strip();
          if (!stripped.isEmpty()) originalQuestion = stripped;
        }
        String narrationPrompt = buildNarrationPrompt(originalQuestion, toolResult);
        log.info("AnthropicService: received tool_result — narrating via ollamaStream");
        String sid = sid(sessionId);
        if (stream) return sseEmitter(out -> streamNarration(narrationPrompt, model, out));
        return ResponseEntity.ok(
            adapter.wrapAnthropic(dispatch.dispatch(narrationPrompt, model, sid), model));
      }
      log.info("AnthropicService: received tool_result — passing through verbatim");
      final String verbatim = toolResult;
      if (stream) return sseEmitter(out -> writeAnthropicSse(verbatim, model, out));
      return ResponseEntity.ok(adapter.wrapAnthropic(verbatim, model));
    }

    // ── Normal prompt ─────────────────────────────────────────────────────
    String rawPrompt = adapter.extractPrompt(body, FormatAdapter.Format.ANTHROPIC);
    String slashTool = utils.extractSlashCommandTool(rawPrompt);
    String slashArgs = null;
    if (slashTool != null) {
      slashArgs = utils.extractSlashCommandArgs(rawPrompt);
      if (slashArgs == null) slashArgs = utils.extractInlineSlashCommandArgs(rawPrompt);
    }
    String prompt = (slashArgs != null) ? slashArgs : utils.stripSystemReminders(rawPrompt);
    String category = dispatch.resolveSpecialistCategory(model);

    if (stream) {
      if (category != null) {
        String sid = sid(sessionId);
        // Key on session+category only — prompt hash is unreliable because Claude Code's two
        // parallel requests carry slightly different message histories/system-reminder blocks.
        String dedupKey = sid + ":" + category;
        long now = System.currentTimeMillis();
        // Evict stale entries so a fresh request always creates a new future.
        recentSpecialistResponses
            .entrySet()
            .removeIf(e -> now - e.getValue().timestamp() > SPECIALIST_DEDUP_WINDOW_MS);
        java.util.concurrent.CompletableFuture<String> newFuture =
            new java.util.concurrent.CompletableFuture<>();
        PendingSpecialistResponse newEntry = new PendingSpecialistResponse(now, newFuture);
        // computeIfAbsent is atomic — exactly one thread inserts newEntry.
        PendingSpecialistResponse winner =
            recentSpecialistResponses.computeIfAbsent(dedupKey, k -> newEntry);
        final String response;
        if (winner == newEntry) {
          // This thread won — do the real work.
          try {
            response = dispatch.routeByCategory(category, sid, prompt);
            newFuture.complete(response);
          } catch (Exception e) {
            newFuture.completeExceptionally(e);
            recentSpecialistResponses.remove(dedupKey, newEntry);
            throw e;
          }
        } else {
          // Another thread is already running — wait for its result.
          log.info(
              "AnthropicService: dedup — waiting on in-flight specialist '{}' for session={}",
              category,
              sid);
          try {
            response = winner.future().get(120, java.util.concurrent.TimeUnit.SECONDS);
          } catch (Exception e) {
            throw new RuntimeException("Dedup wait failed for specialist " + category, e);
          }
        }
        return sseEmitter(out -> writeAnthropicSse(response, model, out));
      }
      String sid = sid(sessionId);
      return sseEmitter(out -> streamOllamaToAnthropicSse(prompt, slashTool, model, sid, out));
    }

    return ResponseEntity.ok(
        adapter.wrapAnthropic(dispatch.dispatch(prompt, model, sessionId), model));
  }

  // ── Model catalogue ───────────────────────────────────────────────────────

  /**
   * Handles {@code GET /v1/models} for Anthropic clients (called via {@link
   * com.lantz.protocol.SharedController}).
   *
   * <p>Returns the cluster model catalogue in Anthropic wire format. Every model ID is prefixed
   * with {@code "claude-"} so Claude Code's model picker accepts and displays them (the picker
   * silently ignores IDs that don't start with {@code claude} or {@code anthropic}).
   *
   * <p>When a subsequent {@code POST /v1/messages} arrives carrying one of these prefixed IDs,
   * {@link #stripClaudePrefix(String)} removes the prefix before routing so the rest of the
   * dispatch pipeline is unaffected.
   *
   * @return a {@code 200 OK} response containing the Anthropic-format model list
   */
  public ResponseEntity<ObjectNode> handleListModels() {
    String[][] entries = localConfig.getModelsList();
    String created = Instant.now().toString();

    ArrayNode data = mapper.createArrayNode();
    for (String[] entry : entries) {
      ObjectNode model = mapper.createObjectNode();
      model.put("type", "model");
      model.put("id", "claude-" + entry[0]);
      // display_name = left column in the Claude Code model picker.
      // Must be the model name/alias (entry[0]), NOT the backend description (entry[1]).
      // Using the description here caused the description to show as the model name in
      // the picker instead of the actual alias (e.g. "Coder - qwen2.5-coder:7b - Mac Mini"
      // appeared where "coder" should have been shown).
      model.put("display_name", entry[0]);
      model.put("created_at", created);
      data.add(model);
    }

    ObjectNode response = mapper.createObjectNode();
    response.set("data", data);
    response.put("has_more", false);
    if (!data.isEmpty()) {
      response.put("first_id", data.get(0).path("id").asText());
      response.put("last_id", data.get(data.size() - 1).path("id").asText());
    } else {
      response.putNull("first_id");
      response.putNull("last_id");
    }

    return ResponseEntity.ok(response);
  }

  /**
   * Strips the {@code "claude-"} prefix that {@link #handleListModels()} adds for Claude Code
   * picker compatibility, unless the remaining stem identifies a real Anthropic model family
   * (sonnet / opus / haiku).
   *
   * <p>Examples:
   *
   * <ul>
   *   <li>{@code "claude-planner"} → {@code "planner"} (route to PlannerAgent)
   *   <li>{@code "claude-qwen2.5:7b"} → {@code "qwen2.5:7b"} (route via registry)
   *   <li>{@code "claude-sonnet-4-6"} → {@code "claude-sonnet-4-6"} (real Anthropic)
   *   <li>{@code "claude-3-5-sonnet-..."} → {@code "claude-3-5-sonnet-..."} (real Anthropic)
   *   <li>{@code "auto"} → {@code "auto"} (no prefix, unchanged)
   * </ul>
   *
   * <p>Real Anthropic names that are not in the registry fall through to FastAgent, preserving
   * today's behaviour and enabling future Anthropic cloud backends.
   */
  static String stripClaudePrefix(String model) {
    if (model == null || !model.startsWith("claude-")) return model;
    String stem = model.substring("claude-".length());
    boolean isRealClaude =
        stem.contains("sonnet") || stem.contains("opus") || stem.contains("haiku");
    return isRealClaude ? model : stem;
  }

  // ── Streaming — from Ollama ───────────────────────────────────────────────

  /**
   * @param slashTool bare tool name from a {@code <command-name>} tag, or {@code null} for
   *     natural-language prompts. When non-null, keyword detection is bypassed and this tool is
   *     used directly.
   */
  private void streamOllamaToAnthropicSse(
      String prompt, String slashTool, String modelHint, String sessionId, SseEmitter emitter)
      throws Exception {
    String msgId = msgId();
    String display = display(modelHint);

    String matchedTool = (slashTool != null) ? slashTool : dispatch.findMcpTool(prompt);
    if (matchedTool != null) {
      String dedupKey = sessionId + ":" + matchedTool;
      long now = System.currentTimeMillis();
      PendingToolUse pending = recentToolUses.get(dedupKey);

      String toolId;
      if (pending != null && now - pending.timestamp() < TOOL_USE_DEDUP_WINDOW_MS) {
        toolId = pending.toolId();
        log.info(
            "AnthropicService: dedup — replaying tool_use '{}' id={} for session={}",
            matchedTool,
            toolId,
            sessionId);
      } else {
        toolId = "toolu_" + UUID.randomUUID().toString().replace("-", "").substring(0, 24);
        recentToolUses.put(dedupKey, new PendingToolUse(now, toolId));
        recentToolUses
            .entrySet()
            .removeIf(e -> now - e.getValue().timestamp() > TOOL_USE_DEDUP_WINDOW_MS);
      }

      log.info("AnthropicService: tool='{}' id={} emitting tool_use SSE", matchedTool, toolId);
      emitMessageStart(msgId, display, emitter);
      emitToolUse(toolId, matchedTool, prompt, emitter);
      return;
    }

    emitMessageStart(msgId, display, emitter);

    ObjectNode blockStart =
        mapper.createObjectNode().put("type", "content_block_start").put("index", 0);
    blockStart.putObject("content_block").put("type", "text").put("text", "");
    emitSse(emitter, "content_block_start", blockStart);
    emitSse(emitter, "ping", mapper.createObjectNode().put("type", "ping"));

    int outputTokens =
        protocolUtils.ollamaStream(
            prompt,
            (text, done) -> {
              if (!done && !text.isEmpty()) {
                ObjectNode delta =
                    mapper.createObjectNode().put("type", "content_block_delta").put("index", 0);
                delta.putObject("delta").put("type", "text_delta").put("text", text);
                emitSse(emitter, "content_block_delta", delta);
              }
            });

    emitSse(
        emitter,
        "content_block_stop",
        mapper.createObjectNode().put("type", "content_block_stop").put("index", 0));
    ObjectNode msgDelta = mapper.createObjectNode().put("type", "message_delta");
    msgDelta.putObject("delta").put("stop_reason", "end_turn").putNull("stop_sequence");
    msgDelta.putObject("usage").put("output_tokens", outputTokens);
    emitSse(emitter, "message_delta", msgDelta);
    emitSse(emitter, "message_stop", mapper.createObjectNode().put("type", "message_stop"));
  }

  // ── Streaming — wrapping a synchronous response ───────────────────────────

  private void writeAnthropicSse(String response, String modelHint, SseEmitter emitter)
      throws IOException {
    String msgId = msgId();
    String display = display(modelHint);

    emitMessageStart(msgId, display, emitter);

    ObjectNode blockStart =
        mapper.createObjectNode().put("type", "content_block_start").put("index", 0);
    blockStart.putObject("content_block").put("type", "text").put("text", "");
    emitSse(emitter, "content_block_start", blockStart);
    emitSse(emitter, "ping", mapper.createObjectNode().put("type", "ping"));

    ObjectNode delta = mapper.createObjectNode().put("type", "content_block_delta").put("index", 0);
    delta.putObject("delta").put("type", "text_delta").put("text", response);
    emitSse(emitter, "content_block_delta", delta);

    emitSse(
        emitter,
        "content_block_stop",
        mapper.createObjectNode().put("type", "content_block_stop").put("index", 0));
    ObjectNode msgDelta = mapper.createObjectNode().put("type", "message_delta");
    msgDelta.putObject("delta").put("stop_reason", "end_turn").putNull("stop_sequence");
    msgDelta.putObject("usage").put("output_tokens", response.length() / 4);
    emitSse(emitter, "message_delta", msgDelta);
    emitSse(emitter, "message_stop", mapper.createObjectNode().put("type", "message_stop"));
  }

  // ── tool_use SSE ──────────────────────────────────────────────────────────

  private void emitEmptyMessage(String msgId, String display, SseEmitter emitter)
      throws IOException {
    emitMessageStart(msgId, display, emitter);
    ObjectNode msgDelta = mapper.createObjectNode().put("type", "message_delta");
    msgDelta.putObject("delta").put("stop_reason", "end_turn").putNull("stop_sequence");
    msgDelta.putObject("usage").put("output_tokens", 0);
    emitSse(emitter, "message_delta", msgDelta);
    emitSse(emitter, "message_stop", mapper.createObjectNode().put("type", "message_stop"));
  }

  private void emitMessageStart(String msgId, String display, SseEmitter emitter)
      throws IOException {
    ObjectNode ms = mapper.createObjectNode().put("type", "message_start");
    ObjectNode msg = ms.putObject("message");
    msg.put("id", msgId).put("type", "message").put("role", "assistant").put("model", display);
    msg.putNull("stop_reason").putNull("stop_sequence").putArray("content");
    msg.putObject("usage").put("input_tokens", 0).put("output_tokens", 1);
    emitSse(emitter, "message_start", ms);
  }

  private void emitToolUse(String toolId, String toolName, String prompt, SseEmitter emitter)
      throws IOException {
    ObjectNode toolArgs =
        protocolUtils.buildToolArguments(mapper, dispatch.getMcpTools(), toolName, prompt);
    String argsJson;
    try {
      argsJson = mapper.writeValueAsString(toolArgs);
    } catch (Exception e) {
      argsJson = "{}";
    }

    String qualifiedName = "mcp__" + dispatch.getMcpServerName() + "__" + toolName;

    ObjectNode blockStart =
        mapper.createObjectNode().put("type", "content_block_start").put("index", 0);
    ObjectNode cb = blockStart.putObject("content_block");
    cb.put("type", "tool_use").put("id", toolId).put("name", qualifiedName);
    cb.putObject("input");
    emitSse(emitter, "content_block_start", blockStart);

    ObjectNode delta = mapper.createObjectNode().put("type", "content_block_delta").put("index", 0);
    delta.putObject("delta").put("type", "input_json_delta").put("partial_json", argsJson);
    emitSse(emitter, "content_block_delta", delta);

    emitSse(
        emitter,
        "content_block_stop",
        mapper.createObjectNode().put("type", "content_block_stop").put("index", 0));

    ObjectNode msgDelta = mapper.createObjectNode().put("type", "message_delta");
    msgDelta.putObject("delta").put("stop_reason", "tool_use").putNull("stop_sequence");
    msgDelta.putObject("usage").put("output_tokens", 10);
    emitSse(emitter, "message_delta", msgDelta);
    emitSse(emitter, "message_stop", mapper.createObjectNode().put("type", "message_stop"));
    log.info("emitToolUse: qualifiedName='{}'", qualifiedName);
  }

  // ── SSE helpers ───────────────────────────────────────────────────────────

  private void emitSse(SseEmitter emitter, String event, ObjectNode data) throws IOException {
    emitter.send(
        SseEmitter.event()
            .name(event)
            .data(mapper.writeValueAsString(data), MediaType.APPLICATION_JSON));
  }

  private SseEmitter sseEmitter(SseTask task) {
    SseEmitter emitter = new SseEmitter(localConfig.getDefaultModelTimeoutMs());
    CompletableFuture.runAsync(
        () -> {
          try {
            task.run(emitter);
            emitter.complete();
          } catch (Exception e) {
            emitter.completeWithError(e);
          }
        });
    return emitter;
  }

  @FunctionalInterface
  private interface SseTask {
    void run(SseEmitter emitter) throws Exception;
  }

  private String display(String modelHint) {
    return (modelHint != null && !modelHint.isBlank())
        ? modelHint
        : localConfig.getDefaultModelName();
  }

  private static String msgId() {
    return "msg_" + UUID.randomUUID().toString().replace("-", "").substring(0, 24);
  }

  private static String sid(String sessionId) {
    return (sessionId != null) ? sessionId : UUID.randomUUID().toString();
  }

  // ── Tool-result narration ─────────────────────────────────────────────────

  private void streamNarration(String narrationPrompt, String modelHint, SseEmitter emitter)
      throws Exception {
    String msgId = msgId();
    String display = display(modelHint);

    emitMessageStart(msgId, display, emitter);

    ObjectNode blockStart =
        mapper.createObjectNode().put("type", "content_block_start").put("index", 0);
    blockStart.putObject("content_block").put("type", "text").put("text", "");
    emitSse(emitter, "content_block_start", blockStart);
    emitSse(emitter, "ping", mapper.createObjectNode().put("type", "ping"));

    int outputTokens =
        protocolUtils.ollamaStream(
            narrationPrompt,
            (text, done) -> {
              if (!done && !text.isEmpty()) {
                ObjectNode delta =
                    mapper.createObjectNode().put("type", "content_block_delta").put("index", 0);
                delta.putObject("delta").put("type", "text_delta").put("text", text);
                emitSse(emitter, "content_block_delta", delta);
              }
            });

    emitSse(
        emitter,
        "content_block_stop",
        mapper.createObjectNode().put("type", "content_block_stop").put("index", 0));
    ObjectNode msgDelta = mapper.createObjectNode().put("type", "message_delta");
    msgDelta.putObject("delta").put("stop_reason", "end_turn").putNull("stop_sequence");
    msgDelta.putObject("usage").put("output_tokens", outputTokens);
    emitSse(emitter, "message_delta", msgDelta);
    emitSse(emitter, "message_stop", mapper.createObjectNode().put("type", "message_stop"));
  }

  private boolean needsNarration(JsonNode body) {
    String toolName = extractCalledToolName(body);
    if (toolName != null) {
      return dispatch.getMcpTools().toolDefinitions().stream()
          .filter(t -> t.name().equals(toolName))
          .findFirst()
          .map(ToolDefinition::needsNarration)
          .orElse(false);
    }
    return false;
  }

  private static String extractCalledToolName(JsonNode body) {
    JsonNode messages = body.path("messages");
    if (!messages.isArray()) return null;
    for (int i = messages.size() - 1; i >= 0; i--) {
      JsonNode msg = messages.get(i);
      if (!"assistant".equals(msg.path("role").asText())) continue;
      JsonNode content = msg.path("content");
      if (!content.isArray()) continue;
      for (JsonNode block : content) {
        if ("tool_use".equals(block.path("type").asText())) {
          String qualifiedName = block.path("name").asText("");
          int sep = qualifiedName.lastIndexOf("__");
          return sep >= 0 ? qualifiedName.substring(sep + 2) : qualifiedName;
        }
      }
    }
    return null;
  }

  private static String buildNarrationPrompt(String originalQuestion, String toolResult) {
    String question = originalQuestion;

    if (question != null) {
      question = question.replaceFirst("(?i)^/?mcp__[^_\\s]+__\\S+\\s+", "").strip();
    }

    if (question != null
        && !question.isBlank()
        && toolResult != null
        && toolResult.startsWith("# Weather for")) {
      String lower = question.toLowerCase();
      boolean hasWeatherContext =
          lower.contains("weather")
              || lower.contains("forecast")
              || lower.contains("temperature")
              || lower.contains("rain")
              || lower.contains("snow")
              || lower.contains("wind")
              || lower.contains("humid")
              || lower.contains("climate");
      if (!hasWeatherContext) question = "What is the weather in " + question + "?";
    }

    String questionLine =
        (question != null && !question.isBlank()) ? "The user asked: " + question + "\n\n" : "";
    return questionLine
        + "The following information was retrieved:\n\n"
        + toolResult
        + "\n\nPlease provide a concise, conversational response based on this data.";
  }

  private static String extractToolUseId(JsonNode body) {
    JsonNode messages = body.path("messages");
    if (!messages.isArray() || messages.isEmpty()) return null;
    JsonNode lastMsg = messages.get(messages.size() - 1);
    JsonNode content = lastMsg.path("content");
    if (!content.isArray()) return null;
    for (JsonNode block : content) {
      if ("tool_result".equals(block.path("type").asText())) {
        String id = block.path("tool_use_id").asText("");
        return id.isBlank() ? null : id;
      }
    }
    return null;
  }

  private String extractMostRecentUserQuestion(JsonNode body) {
    JsonNode messages = body.path("messages");
    if (!messages.isArray()) return null;
    for (int i = messages.size() - 1; i >= 0; i--) {
      JsonNode msg = messages.get(i);
      if (!"user".equals(msg.path("role").asText())) continue;
      JsonNode content = msg.path("content");
      if (content.isTextual()) {
        String raw = content.asText();
        String cmdArgs = utils.extractSlashCommandArgs(raw);
        if (cmdArgs != null) return cmdArgs;
        String stripped = utils.stripSystemReminders(raw);
        if (!stripped.isBlank()) return stripped;
      }
      if (content.isArray()) {
        boolean allToolResults = true;
        for (JsonNode block : content) {
          if (!"tool_result".equals(block.path("type").asText())) {
            allToolResults = false;
            break;
          }
        }
        if (allToolResults) continue;
        for (JsonNode block : content) {
          if ("text".equals(block.path("type").asText())) {
            String t = block.path("text").asText("");
            if (!t.isBlank()) {
              String cmdArgs = utils.extractSlashCommandArgs(t);
              if (cmdArgs != null) return cmdArgs;
              String stripped = utils.stripSystemReminders(t);
              if (!stripped.isBlank()) return stripped;
            }
          }
        }
      }
    }
    return null;
  }
}
