package com.lantz.airouter.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lantz.airouter.tools.FormatAdapter;
import com.lantz.airouter.memory.SessionIdExtractor;
import com.lantz.airouter.tools.DispatchService;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * Handles the OpenAI Chat Completions wire format.
 *
 * Endpoints
 * ─────────
 *   POST /v1/chat/completions — used by Continue.dev, React apps, and generic OpenAI clients
 *   GET  /v1/models           — returns all registry keys as model entries
 *
 * Streaming
 * ─────────
 * When stream:true the response is text/event-stream using the OpenAI SSE format:
 *   data: {"id":"...","object":"chat.completion.chunk","choices":[{"delta":{"content":"..."}}]}
 *   data: [DONE]
 */
@RestController
public class OpenAiController {

    private static final Logger log = LoggerFactory.getLogger(OpenAiController.class);

    private final DispatchService    dispatch;
    private final FormatAdapter      adapter;
    private final SessionIdExtractor sessionIdExtractor;
    private final ObjectMapper       mapper = new ObjectMapper();

    public OpenAiController(DispatchService dispatch,
                             FormatAdapter adapter,
                             SessionIdExtractor sessionIdExtractor) {
        this.dispatch           = dispatch;
        this.adapter            = adapter;
        this.sessionIdExtractor = sessionIdExtractor;
    }

    @PostMapping(value = "/v1/chat/completions", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Object chatCompletions(@RequestBody JsonNode body, HttpServletRequest req) {
        String prompt    = adapter.extractPrompt(body, FormatAdapter.Format.OPENAI);
        String model     = adapter.extractModel(body);
        String convId    = adapter.extractConversationId(body);
        String apiKey    = req.getHeader("Authorization");
        String sessionId = sessionIdExtractor.extract(req, convId, apiKey);
        boolean stream   = body.path("stream").asBoolean(false);

        String category = dispatch.resolveSpecialistCategory(model);

        if (stream) {
            if (category != null) {
                String sid      = sid(sessionId);
                String response = dispatch.routeByCategory(category, sid, prompt);
                return sseEmitter(emitter -> writeOpenAiSse(response, model, emitter));
            }
            return sseEmitter(emitter -> streamOllamaToOpenAiSse(prompt, model, emitter));
        }

        return ResponseEntity.ok(adapter.wrapOpenAi(
                dispatch.dispatch(prompt, model, sessionId), model));
    }

    /** Returns all registry keys as OpenAI-format model entries. */
    @GetMapping(value = "/v1/models", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ObjectNode> listModels() {
        ObjectNode root = mapper.createObjectNode().put("object", "list");
        ArrayNode data = mapper.createArrayNode();
        dispatch.getModelAliasRegistry().keySet().stream().sorted().forEach(name -> {
            ObjectNode entry = mapper.createObjectNode();
            entry.put("id", name).put("object", "model")
                 .put("created", 0).put("owned_by", "private-cluster");
            data.add(entry);
        });
        root.set("data", data);
        return ResponseEntity.ok(root);
    }

    // ── OpenAI SSE — streaming from Ollama ───────────────────────────────────

    private void streamOllamaToOpenAiSse(String prompt, String modelHint,
                                          SseEmitter emitter) throws Exception {
        String chatId  = chatId();
        String display = display(modelHint);
        long created   = Instant.now().getEpochSecond();

        emitChunk(emitter, chatId, display, created, "assistant", "", null);

        dispatch.ollamaStream(prompt, (text, done) -> {
            if (!done && !text.isEmpty())
                emitChunk(emitter, chatId, display, created, null, text, null);
        });

        emitChunk(emitter, chatId, display, created, null, "", "stop");
        emitter.send(SseEmitter.event().data("[DONE]"));
    }

    // ── OpenAI SSE — wrapping a synchronous response ─────────────────────────

    private void writeOpenAiSse(String response, String modelHint,
                                  SseEmitter emitter) throws IOException {
        String chatId  = chatId();
        String display = display(modelHint);
        long created   = Instant.now().getEpochSecond();

        emitChunk(emitter, chatId, display, created, "assistant", "", null);
        emitChunk(emitter, chatId, display, created, null, response, null);
        emitChunk(emitter, chatId, display, created, null, "", "stop");
        emitter.send(SseEmitter.event().data("[DONE]"));
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private void emitChunk(SseEmitter emitter, String id, String model, long created,
                            String role, String content, String finishReason) throws IOException {
        ObjectNode delta = mapper.createObjectNode();
        if (role    != null) delta.put("role",    role);
        if (content != null) delta.put("content", content);

        ObjectNode choice = mapper.createObjectNode().put("index", 0);
        choice.set("delta", delta);
        if (finishReason != null) choice.put("finish_reason", finishReason);
        else choice.putNull("finish_reason");

        ObjectNode chunk = mapper.createObjectNode()
                .put("id", id).put("object", "chat.completion.chunk")
                .put("created", created).put("model", model);
        chunk.putArray("choices").add(choice);

        emitter.send(SseEmitter.event()
                .data(mapper.writeValueAsString(chunk), MediaType.APPLICATION_JSON));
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

    private static String chatId() {
        return "chatcmpl-" + UUID.randomUUID().toString().replace("-", "").substring(0, 24);
    }

    private static String sid(String sessionId) {
        return (sessionId != null) ? sessionId : UUID.randomUUID().toString();
    }
}
