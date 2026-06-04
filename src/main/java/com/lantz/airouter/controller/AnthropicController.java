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
     * Claude Code routinely sends two parallel /v1/messages requests for the same
     * prompt; both would detect the same tool and emit duplicate tool_use SSE blocks,
     * causing Claude Code to call /mcp tools/call twice.
     *
     * Key: sessionId + ":" + toolName — Value: timestamp of the last emission.
     * An entry is considered fresh for {@link #TOOL_USE_DEDUP_WINDOW_MS} milliseconds.
     * Expired entries are evicted lazily on insertion.
     */
    private final java.util.concurrent.ConcurrentHashMap<String, Long> recentToolUses =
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
            log.info("AnthropicController: received tool_result");
            if (stream) return sseEmitter(out -> writeAnthropicSse(toolResult, model, out));
            return ResponseEntity.ok(adapter.wrapAnthropic(toolResult, model));
        }

        // ── Normal prompt ──────────────────────────────────────────────────────
        String prompt   = DispatchService.stripSystemReminders(
                adapter.extractPrompt(body, FormatAdapter.Format.ANTHROPIC));
        String category = dispatch.resolveSpecialistCategory(model);

        if (stream) {
            if (category != null) {
                String sid      = sid(sessionId);
                String response = dispatch.routeByCategory(category, sid, prompt);
                return sseEmitter(out -> writeAnthropicSse(response, model, out));
            }
            String sid = sid(sessionId);
            return sseEmitter(out -> streamOllamaToAnthropicSse(prompt, model, sid, out));
        }

        return ResponseEntity.ok(adapter.wrapAnthropic(
                dispatch.dispatch(prompt, model, sessionId), model));
    }

    // ── Anthropic SSE — streaming from Ollama ─────────────────────────────────

    private void streamOllamaToAnthropicSse(String prompt, String modelHint,
                                             String sessionId, SseEmitter emitter) throws Exception {
        String msgId   = msgId();
        String display = display(modelHint);

        // Check for MCP tool BEFORE emitting any SSE events — tool_use and text
        // content blocks have different types and cannot be mixed in one message.
        String matchedTool = dispatch.mcpTools.findMcpTool(prompt);
        if (matchedTool != null) {
            // ── Duplicate detection ────────────────────────────────────────────
            // Claude Code sends two parallel /v1/messages requests for the same prompt.
            // Both would detect the same tool and emit duplicate tool_use blocks, causing
            // /mcp tools/call to be called twice.  Guard with a per-session dedup window.
            String dedupKey = sessionId + ":" + matchedTool;
            long   now      = System.currentTimeMillis();
            Long   last     = recentToolUses.get(dedupKey);
            if (last != null && now - last < TOOL_USE_DEDUP_WINDOW_MS) {
                log.info("AnthropicController: dedup — suppressing duplicate tool_use '{}' for session={}",
                        matchedTool, sessionId);
                // Emit a complete but content-free Anthropic SSE sequence rather than
                // closing the stream abruptly.  An abrupt close leaves Claude Code unable
                // to determine which of its two parallel responses is authoritative, causing
                // it to fall back to generating its own text answer.  A proper empty message
                // (stop_reason: end_turn, zero output tokens) is a clean "nothing to add"
                // signal that Claude Code discards without generating a fallback response.
                emitEmptyMessage(msgId, display, emitter);
                return;
            }
            recentToolUses.put(dedupKey, now);
            // Evict stale entries lazily so the map doesn't grow unboundedly
            recentToolUses.entrySet().removeIf(e -> now - e.getValue() > TOOL_USE_DEDUP_WINDOW_MS);

            log.info("AnthropicController: tool='{}' detected, emitting tool_use SSE", matchedTool);
            emitMessageStart(msgId, display, emitter);
            emitToolUse(matchedTool, prompt, emitter);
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

    /**
     * Emits a complete, well-formed Anthropic SSE sequence with no content — used for
     * suppressed duplicate requests.  The sequence is:
     * {@code message_start → message_delta(stop_reason=end_turn) → message_stop}
     *
     * <p>Claude Code treats this as "the model completed with nothing to say" and
     * discards the response, relying on the first (non-suppressed) request instead.
     * An abruptly-closed empty stream causes Claude Code to generate its own fallback
     * text answer, which is why a proper completion is necessary.</p>
     */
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

    private void emitToolUse(String toolName, String prompt, SseEmitter emitter) throws IOException {
        String toolId  = "toolu_" + UUID.randomUUID().toString().replace("-", "").substring(0, 24);
        // Pass the McpToolProvider so buildToolArguments can look up the tool's actual
        // parameter names for dynamically discovered external tools (e.g. "location" for
        // a weather tool rather than the generic "input" fallback).
        ObjectNode toolArgs = McpTools.buildToolArguments(mapper, dispatch.mcpTools, toolName, prompt);
        String argsJson;
        try { argsJson = mapper.writeValueAsString(toolArgs); } catch (Exception e) { argsJson = "{}"; }

        ObjectNode blockStart = mapper.createObjectNode()
                .put("type", "content_block_start").put("index", 0);
        ObjectNode cb = blockStart.putObject("content_block");
        cb.put("type", "tool_use").put("id", toolId).put("name", toolName);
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
        log.info("emitToolUse: tool='{}' prompt='{}'", toolName, prompt);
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
}
