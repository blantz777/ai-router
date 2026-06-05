package com.lantz.airouter.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lantz.airouter.tools.FormatAdapter;
import com.lantz.airouter.memory.SessionIdExtractor;
import com.lantz.airouter.tools.DispatchService;
import com.lantz.airouter.tools.McpTools;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * Handles the Anthropic Messages API wire format.
 *
 * Endpoints
 * ─────────
 *   POST /v1/messages — used by Claude Code (stream:true) and compatible clients
 *
 * Streaming
 * ─────────
 * When stream:true the response is text/event-stream using the Anthropic SSE
 * format: message_start → content_block_start → content_block_delta* →
 *         content_block_stop → message_delta → message_stop
 *
 * MCP tool_use
 * ────────────
 * If the prompt matches an MCP tool (via DispatchService.mcpTools.findMcpTool),
 * a tool_use SSE sequence is emitted instead of text. Claude Code then calls
 * POST /mcp tools/call, and returns the result here as a tool_result message.
 */
@RestController
public class AnthropicController {

    private static final Logger log = LoggerFactory.getLogger(AnthropicController.class);

    private final DispatchService dispatch;
    private final FormatAdapter   adapter;
    private final SessionIdExtractor sessionIdExtractor;
    private final ObjectMapper mapper = new ObjectMapper();

    /**
     * Tracks recently-emitted tool_use blocks to deduplicate concurrent requests.
     *
     * <p>Claude Code routinely sends two parallel /v1/messages requests for the same
     * prompt. The correct behaviour mirrors the real Anthropic API: both requests must
     * return the <em>same</em> {@code tool_use} block with the <em>same</em>
     * {@code tool_id}. Claude Code then deduplicates tool calls by {@code tool_id} and
     * only calls the MCP server once. If the duplicate returns a different
     * {@code stop_reason} (e.g. {@code end_turn}) the duplicate response wins and the
     * tool is never invoked.</p>
     *
     * <p>Key: {@code sessionId + ":" + toolName}.<br>
     * Value: a {@link PendingToolUse} carrying the timestamp and the {@code tool_id}
     * that was emitted to the first request. Expired entries (older than
     * {@link #TOOL_USE_DEDUP_WINDOW_MS}) are evicted lazily.</p>
     */
    private record PendingToolUse(long timestamp, String toolId) {}
    private final java.util.concurrent.ConcurrentHashMap<String, PendingToolUse> recentToolUses =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final long TOOL_USE_DEDUP_WINDOW_MS = 30_000; // 30 s

    public AnthropicController(DispatchService dispatch,
                                FormatAdapter adapter,
                                SessionIdExtractor sessionIdExtractor) {
        this.dispatch           = dispatch;
        this.adapter            = adapter;
        this.sessionIdExtractor = sessionIdExtractor;
    }

    @PostMapping(value = "/v1/messages", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Object messages(@RequestBody JsonNode body, HttpServletRequest req) {
        String model     = adapter.extractModel(body);
        String apiKey    = req.getHeader("x-api-key");
        String sessionId = sessionIdExtractor.extract(req, null, apiKey);
        boolean stream   = body.path("stream").asBoolean(false);

        // ── tool_result follow-up ─────────────────────────────────────────────
        // After the router emits a tool_use block, Claude Code calls /mcp, then
        // sends the result back here as a tool_result message.
        String toolResult = DispatchService.extractToolResultText(body);
        if (toolResult != null) {
            // Deduplicate tool_results: both parallel requests send the result back.
            // Suppress the second by checking the tool_use_id.
            String toolUseId = extractToolUseId(body);
            if (toolUseId != null) {
                String resultDedupKey = sessionId + ":result:" + toolUseId;
                long   now = System.currentTimeMillis();
                PendingToolUse existing = recentToolUses.get(resultDedupKey);
                if (existing != null && now - existing.timestamp() < TOOL_USE_DEDUP_WINDOW_MS) {
                    log.info("AnthropicController: dedup — suppressing duplicate tool_result for id={}", toolUseId);
                    return sseEmitter(out -> emitEmptyMessage(msgId(), display(model), out));
                }
                recentToolUses.put(resultDedupKey, new PendingToolUse(now, toolUseId));
            }

            // Pass the tool result + original question to qwen2.5:7b for conversational narration.
            // Real Anthropic Claude does this automatically; we replicate it here so the user
            // gets a readable response rather than raw tool output.
            String originalQuestion = extractMostRecentUserQuestion(body);
            // Strip the "Use toolname: " prefix that the default buildPromptMessage injects
            // for MCP prompt slash commands — qwen2.5:7b should see a natural question, not
            // a tool invocation string, when narrating the tool result.
            if (originalQuestion != null) {
                String stripped = originalQuestion.replaceFirst("(?i)^Use [\\w_]+:\\s*", "").strip();
                if (!stripped.isEmpty()) originalQuestion = stripped;
            }
            String narrationPrompt  = buildNarrationPrompt(originalQuestion, toolResult);
            log.info("AnthropicController: received tool_result — narrating via ollamaStream");
            String sid = sid(sessionId);
            if (stream) return sseEmitter(out -> streamNarration(narrationPrompt, model, sid, out));
            return ResponseEntity.ok(adapter.wrapAnthropic(
                    dispatch.dispatch(narrationPrompt, model, sid), model));
        }

        // ── Normal prompt ──────────────────────────────────────────────────────
        // Extract raw prompt before stripping.
        // For MCP prompt slash commands Claude Code injects three tags:
        //   <command-name>  — the qualified tool name, used to set slashTool
        //   <command-message> — text from buildPromptMessage(); keyword-rich, use as prompt
        //   <command-args>  — raw user argument (e.g. "Tampa, FL"); may lack keywords
        // stripSystemReminders discards <command-message> content, so we extract it
        // before stripping and use it as the effective prompt when present.
        String rawPrompt    = adapter.extractPrompt(body, FormatAdapter.Format.ANTHROPIC);
        // slashTool: bare tool name from <command-name> or <command-message> tag.
        // Checked in both because Claude Code's format varies; also handles a leading
        // "/" that some versions inject before the mcp__ qualified name.
        String slashTool    = DispatchService.extractSlashCommandTool(rawPrompt);
        // For MCP prompt slash commands (slashTool set), prefer <command-args> content
        // (clean, tagged argument). If absent — e.g. when Claude Code fails to parse a
        // multi-word inline argument and injects <local-command-stdout>Unknown command
        // instead — fall back to extracting the argument from the raw slash command text.
        String slashArgs    = null;
        if (slashTool != null) {
            slashArgs = DispatchService.extractSlashCommandArgs(rawPrompt);
            if (slashArgs == null) {
                slashArgs = DispatchService.extractInlineSlashCommandArgs(rawPrompt);
            }
        }
        String prompt       = (slashArgs != null)
                ? slashArgs
                : DispatchService.stripSystemReminders(rawPrompt);
        String category     = dispatch.resolveSpecialistCategory(model);

        if (stream) {
            if (category != null) {
                String sid      = sid(sessionId);
                String response = dispatch.routeByCategory(category, sid, prompt);
                return sseEmitter(out -> writeAnthropicSse(response, model, out));
            }
            String sid = sid(sessionId);
            return sseEmitter(out -> streamOllamaToAnthropicSse(prompt, slashTool, model, sid, out));
        }

        return ResponseEntity.ok(adapter.wrapAnthropic(
                dispatch.dispatch(prompt, model, sessionId), model));
    }

    // ── Anthropic SSE — streaming from Ollama ─────────────────────────────────

    /**
     * @param slashTool bare tool name extracted from a {@code <command-name>} tag before
     *                  stripping (e.g. {@code "generate_image"}), or {@code null} for a
     *                  normal natural-language prompt.  When non-null, tool detection via
     *                  keyword matching is bypassed and this tool is used directly — needed
     *                  because the stripped {@code <command-args>} content (e.g.
     *                  {@code "a full moon at dusk"}) rarely contains detection keywords.
     */
    private void streamOllamaToAnthropicSse(String prompt, String slashTool, String modelHint,
                                             String sessionId, SseEmitter emitter) throws Exception {
        String msgId   = msgId();
        String display = display(modelHint);

        // Check for MCP tool BEFORE emitting any SSE events — tool_use and text
        // content blocks have different types and cannot be mixed in one message.
        // Slash commands supply the tool name explicitly; natural-language prompts
        // use keyword detection.
        String matchedTool = (slashTool != null) ? slashTool : dispatch.mcpTools.findMcpTool(prompt);
        if (matchedTool != null) {
            // ── Duplicate detection ────────────────────────────────────────────
            // Claude Code sends two parallel /v1/messages requests for the same prompt.
            // The correct response mirrors real Anthropic: BOTH requests must return the
            // SAME tool_use block with the SAME tool_id.  Claude Code deduplicates tool
            // calls by tool_id and only calls /mcp once.  Returning a different
            // stop_reason (e.g. end_turn) on the duplicate causes Claude Code to treat
            // the duplicate as authoritative and suppress the first tool_use entirely.
            String         dedupKey = sessionId + ":" + matchedTool;
            long           now      = System.currentTimeMillis();
            PendingToolUse pending  = recentToolUses.get(dedupKey);

            String toolId; // the tool_id that appears in the tool_use block
            if (pending != null && now - pending.timestamp() < TOOL_USE_DEDUP_WINDOW_MS) {
                // Duplicate: replay the same tool_use block with the same tool_id
                // so Claude Code can deduplicate and fire the MCP call exactly once.
                toolId = pending.toolId();
                log.info("AnthropicController: dedup — replaying tool_use '{}' id={} for session={}",
                        matchedTool, toolId, sessionId);
            } else {
                // First occurrence: generate a new tool_id and register it
                toolId = "toolu_" + UUID.randomUUID().toString().replace("-", "").substring(0, 24);
                recentToolUses.put(dedupKey, new PendingToolUse(now, toolId));
                // Evict stale entries lazily
                recentToolUses.entrySet().removeIf(e -> now - e.getValue().timestamp() > TOOL_USE_DEDUP_WINDOW_MS);
            }

            log.info("AnthropicController: tool='{}' id={} emitting tool_use SSE", matchedTool, toolId);
            emitMessageStart(msgId, display, emitter);
            emitToolUse(toolId, matchedTool, prompt, emitter);
            return;
        }

        // ── message_start ──────────────────────────────────────────────────────
        emitMessageStart(msgId, display, emitter);

        ObjectNode blockStart = mapper.createObjectNode()
                .put("type", "content_block_start").put("index", 0);
        blockStart.putObject("content_block").put("type", "text").put("text", "");
        emitSse(emitter, "content_block_start", blockStart);
        emitSse(emitter, "ping", mapper.createObjectNode().put("type", "ping"));

        // ── token stream ───────────────────────────────────────────────────────
        int outputTokens = dispatch.ollamaStream(prompt, (text, done) -> {
            if (!done && !text.isEmpty()) {
                ObjectNode delta = mapper.createObjectNode()
                        .put("type", "content_block_delta").put("index", 0);
                delta.putObject("delta").put("type", "text_delta").put("text", text);
                emitSse(emitter, "content_block_delta", delta);
            }
        });

        // ── epilogue ───────────────────────────────────────────────────────────
        emitSse(emitter, "content_block_stop",
                mapper.createObjectNode().put("type", "content_block_stop").put("index", 0));
        ObjectNode msgDelta = mapper.createObjectNode().put("type", "message_delta");
        msgDelta.putObject("delta").put("stop_reason", "end_turn").putNull("stop_sequence");
        msgDelta.putObject("usage").put("output_tokens", outputTokens);
        emitSse(emitter, "message_delta", msgDelta);
        emitSse(emitter, "message_stop", mapper.createObjectNode().put("type", "message_stop"));
    }

    // ── Anthropic SSE — wrapping a synchronous response ───────────────────────

    private void writeAnthropicSse(String response, String modelHint,
                                    SseEmitter emitter) throws IOException {
        String msgId   = msgId();
        String display = display(modelHint);

        emitMessageStart(msgId, display, emitter);

        ObjectNode blockStart = mapper.createObjectNode()
                .put("type", "content_block_start").put("index", 0);
        blockStart.putObject("content_block").put("type", "text").put("text", "");
        emitSse(emitter, "content_block_start", blockStart);
        emitSse(emitter, "ping", mapper.createObjectNode().put("type", "ping"));

        ObjectNode delta = mapper.createObjectNode()
                .put("type", "content_block_delta").put("index", 0);
        delta.putObject("delta").put("type", "text_delta").put("text", response);
        emitSse(emitter, "content_block_delta", delta);

        emitSse(emitter, "content_block_stop",
                mapper.createObjectNode().put("type", "content_block_stop").put("index", 0));
        ObjectNode msgDelta = mapper.createObjectNode().put("type", "message_delta");
        msgDelta.putObject("delta").put("stop_reason", "end_turn").putNull("stop_sequence");
        msgDelta.putObject("usage").put("output_tokens", response.length() / 4);
        emitSse(emitter, "message_delta", msgDelta);
        emitSse(emitter, "message_stop", mapper.createObjectNode().put("type", "message_stop"));
    }

    // ── tool_use SSE ──────────────────────────────────────────────────────────

    /** Emits a well-formed but empty Anthropic SSE sequence — used for duplicate suppression. */
    private void emitEmptyMessage(String msgId, String display, SseEmitter emitter) throws IOException {
        emitMessageStart(msgId, display, emitter);
        ObjectNode msgDelta = mapper.createObjectNode().put("type", "message_delta");
        msgDelta.putObject("delta").put("stop_reason", "end_turn").putNull("stop_sequence");
        msgDelta.putObject("usage").put("output_tokens", 0);
        emitSse(emitter, "message_delta", msgDelta);
        emitSse(emitter, "message_stop", mapper.createObjectNode().put("type", "message_stop"));
    }

    private void emitMessageStart(String msgId, String display, SseEmitter emitter) throws IOException {
        ObjectNode ms = mapper.createObjectNode().put("type", "message_start");
        ObjectNode msg = ms.putObject("message");
        msg.put("id", msgId).put("type", "message").put("role", "assistant").put("model", display);
        msg.putNull("stop_reason").putNull("stop_sequence").putArray("content");
        msg.putObject("usage").put("input_tokens", 0).put("output_tokens", 1);
        emitSse(emitter, "message_start", ms);
    }

    private void emitToolUse(String toolId, String toolName, String prompt,
                              SseEmitter emitter) throws IOException {
        // Pass the McpToolProvider so buildToolArguments can look up the tool's actual
        // parameter names for dynamically discovered external tools (e.g. "location" for
        // a weather tool rather than the generic "input" fallback).
        ObjectNode toolArgs = McpTools.buildToolArguments(mapper, dispatch.mcpTools, toolName, prompt);
        String argsJson;
        try { argsJson = mapper.writeValueAsString(toolArgs); } catch (Exception e) { argsJson = "{}"; }

        // Claude Code namespaces MCP tools as "mcp__{serverKey}__{toolName}".
        // The tool_use block must use this qualified name so Claude Code can match
        // it against its catalog and know which MCP server to call.
        // The serverKey comes from the key in ~/.claude/settings.json mcpServers,
        // which matches McpTools.mcpServerName() ("private-cluster").
        String qualifiedName = "mcp__" + dispatch.mcpTools.mcpServerName() + "__" + toolName;

        ObjectNode blockStart = mapper.createObjectNode()
                .put("type", "content_block_start").put("index", 0);
        ObjectNode cb = blockStart.putObject("content_block");
        cb.put("type", "tool_use").put("id", toolId).put("name", qualifiedName);
        cb.putObject("input");
        emitSse(emitter, "content_block_start", blockStart);

        ObjectNode delta = mapper.createObjectNode()
                .put("type", "content_block_delta").put("index", 0);
        delta.putObject("delta").put("type", "input_json_delta").put("partial_json", argsJson);
        emitSse(emitter, "content_block_delta", delta);

        emitSse(emitter, "content_block_stop",
                mapper.createObjectNode().put("type", "content_block_stop").put("index", 0));

        ObjectNode msgDelta = mapper.createObjectNode().put("type", "message_delta");
        msgDelta.putObject("delta").put("stop_reason", "tool_use").putNull("stop_sequence");
        msgDelta.putObject("usage").put("output_tokens", 10);
        emitSse(emitter, "message_delta", msgDelta);
        emitSse(emitter, "message_stop", mapper.createObjectNode().put("type", "message_stop"));
        log.info("emitToolUse: qualifiedName='{}'", qualifiedName);
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private void emitSse(SseEmitter emitter, String event, ObjectNode data) throws IOException {
        emitter.send(SseEmitter.event()
                .name(event)
                .data(mapper.writeValueAsString(data), MediaType.APPLICATION_JSON));
    }

    private SseEmitter sseEmitter(SseTask task) {
        SseEmitter emitter = new SseEmitter(dispatch.getSseTimeoutMs());
        CompletableFuture.runAsync(() -> {
            try { task.run(emitter); emitter.complete(); }
            catch (Exception e) { emitter.completeWithError(e); }
        });
        return emitter;
    }

    @FunctionalInterface
    private interface SseTask { void run(SseEmitter emitter) throws Exception; }

    private String display(String modelHint) {
        return (modelHint != null && !modelHint.isBlank()) ? modelHint : dispatch.getFastModelName();
    }

    private static String msgId() {
        return "msg_" + UUID.randomUUID().toString().replace("-", "").substring(0, 24);
    }

    private static String sid(String sessionId) {
        return (sessionId != null) ? sessionId : UUID.randomUUID().toString();
    }

    // ── Tool-result narration helpers ─────────────────────────────────────────

    /**
     * Streams the tool-result narration through qwen2.5:7b without triggering
     * tool detection.  The prompt already contains the structured data; we just
     * want the model to turn it into a conversational response.
     */
    private void streamNarration(String narrationPrompt, String modelHint,
                                  String sessionId, SseEmitter emitter) throws Exception {
        String msgId   = msgId();
        String display = display(modelHint);

        emitMessageStart(msgId, display, emitter);

        ObjectNode blockStart = mapper.createObjectNode()
                .put("type", "content_block_start").put("index", 0);
        blockStart.putObject("content_block").put("type", "text").put("text", "");
        emitSse(emitter, "content_block_start", blockStart);
        emitSse(emitter, "ping", mapper.createObjectNode().put("type", "ping"));

        int outputTokens = dispatch.ollamaStream(narrationPrompt, (text, done) -> {
            if (!done && !text.isEmpty()) {
                ObjectNode delta = mapper.createObjectNode()
                        .put("type", "content_block_delta").put("index", 0);
                delta.putObject("delta").put("type", "text_delta").put("text", text);
                emitSse(emitter, "content_block_delta", delta);
            }
        });

        emitSse(emitter, "content_block_stop",
                mapper.createObjectNode().put("type", "content_block_stop").put("index", 0));
        ObjectNode msgDelta = mapper.createObjectNode().put("type", "message_delta");
        msgDelta.putObject("delta").put("stop_reason", "end_turn").putNull("stop_sequence");
        msgDelta.putObject("usage").put("output_tokens", outputTokens);
        emitSse(emitter, "message_delta", msgDelta);
        emitSse(emitter, "message_stop", mapper.createObjectNode().put("type", "message_stop"));
    }

    /**
     * Builds a narration prompt that asks qwen2.5:7b to summarise tool output
     * conversationally. The structured data from the tool is embedded verbatim so
     * the model can reference all the details without calling the tool again.
     */
    private static String buildNarrationPrompt(String originalQuestion, String toolResult) {
        String question = originalQuestion;

        // When the question is a bare location name (e.g. "Tampa, fl" from a slash-command
        // <command-args>) with no weather keywords, qwen2.5:7b lacks context and may ask
        // for clarification instead of narrating the data.  Detect this by checking for
        // weather-related words; if none are present AND the result looks like weather data,
        // wrap the location in a natural question so the model narrates correctly.
        // Strip slash-command prefix if the question starts with the raw command text
        // (e.g. "/mcp__private-cluster__get_weather_forecast the weather tomorrow in Tampa, FL")
        if (question != null) {
            question = question.replaceFirst("(?i)^/?mcp__[^_\\s]+__\\S+\\s+", "").strip();
            if (question.isEmpty()) question = null;
        }

        if (question != null && !question.isBlank()
                && toolResult != null && toolResult.startsWith("# Weather for")) {
            String lower = question.toLowerCase();
            boolean hasWeatherContext =
                    lower.contains("weather") || lower.contains("forecast")
                    || lower.contains("temperature") || lower.contains("rain")
                    || lower.contains("snow")  || lower.contains("wind")
                    || lower.contains("humid") || lower.contains("climate");
            if (!hasWeatherContext) {
                question = "What is the weather in " + question + "?";
            }
        }

        String questionLine = (question != null && !question.isBlank())
                ? "The user asked: " + question + "\n\n"
                : "";
        return questionLine
                + "The following information was retrieved:\n\n"
                + toolResult
                + "\n\nPlease provide a concise, conversational response based on this data.";
    }

    /**
     * Extracts the {@code tool_use_id} from the most recent tool_result block so
     * duplicate tool_result submissions (from Claude Code's parallel requests) can
     * be detected and suppressed.
     */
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

    /**
     * Extracts the most recent user question from the conversation history.
     *
     * <p>In multi-turn conversations the messages array can contain several user
     * messages: the original question, then tool_result follow-ups, then a new
     * question, another tool_result, etc.  Walking forward and taking the first
     * user message would return a stale question from a previous turn.  Instead
     * we walk <em>backwards</em> to find the nearest user message that is not a
     * pure {@code tool_result} block — that is the question that triggered the
     * current tool call.</p>
     *
     * <p>Example: if the history is {@code ["weather in LV?", tool_result,
     * "generate moon image", tool_result]}, this returns "generate moon image",
     * not "weather in LV?".</p>
     */
    private static String extractMostRecentUserQuestion(JsonNode body) {
        JsonNode messages = body.path("messages");
        if (!messages.isArray()) return null;
        for (int i = messages.size() - 1; i >= 0; i--) {
            JsonNode msg = messages.get(i);
            if (!"user".equals(msg.path("role").asText())) continue;
            JsonNode content = msg.path("content");
            // Simple string content — always a real question.
            // For MCP prompt slash commands the raw text contains both the
            // buildPromptMessage text (e.g. "Weather forecast for Tampa, FL")
            // and <command-args> (e.g. "Tampa, FL"). Prefer <command-args>
            // when present — it is the actual user input and makes a cleaner
            // narration question than the combined multi-line string.
            if (content.isTextual()) {
                String raw     = content.asText();
                String cmdArgs = DispatchService.extractSlashCommandArgs(raw);
                if (cmdArgs != null) return cmdArgs;
                String stripped = DispatchService.stripSystemReminders(raw);
                if (!stripped.isBlank()) return stripped;
            }
            // Array of content blocks — skip messages whose blocks are all tool_result
            // (those are tool responses, not the user's question)
            if (content.isArray()) {
                boolean allToolResults = true;
                for (JsonNode block : content) {
                    if (!"tool_result".equals(block.path("type").asText())) {
                        allToolResults = false;
                        break;
                    }
                }
                if (allToolResults) continue;
                // Extract text from the non-tool_result blocks.
                // Prefer <command-args> content (clean user input) over the full
                // stripped text which may include buildPromptMessage boilerplate.
                for (JsonNode block : content) {
                    if ("text".equals(block.path("type").asText())) {
                        String t = block.path("text").asText("");
                        if (!t.isBlank()) {
                            String cmdArgs = DispatchService.extractSlashCommandArgs(t);
                            if (cmdArgs != null) return cmdArgs;
                            String stripped = DispatchService.stripSystemReminders(t);
                            if (!stripped.isBlank()) return stripped;
                        }
                    }
                }
            }
        }
        return null;
    }
}
