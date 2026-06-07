package com.lantz.protocol.openai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lantz.protocol.interfaces.LocalConfig;
import com.lantz.protocol.utils.FormatAdapter;
import com.lantz.protocol.utils.ProtocolUtils;
import com.lantz.airouter.service.ClusterService;
import com.lantz.protocol.utils.SessionIdExtractor;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * Business logic for the OpenAI Chat Completions wire format.
 *
 * <p>Handles:</p>
 * <ul>
 *   <li>{@code POST /v1/chat/completions} — both streaming (SSE) and non-streaming paths.
 *       Specialist-category requests (plan/code/review/rag) are dispatched synchronously and
 *       wrapped as a single SSE payload; all other requests are streamed live from Ollama.</li>
 *   <li>{@code GET /v1/models} — returns the cluster model catalogue in OpenAI list format.</li>
 * </ul>
 *
 * <p>{@link OpenAiController} is a thin HTTP delegate; all logic lives here.</p>
 */
@Service
public class OpenAiService {

    private final ClusterService    dispatch;
    private final FormatAdapter      adapter;
    private final SessionIdExtractor sessionIdExtractor;
    private final ProtocolUtils         protocolUtils;
    private final LocalConfig          localConfig;
    private final ObjectMapper       mapper = new ObjectMapper();

    /**
     * Creates an {@code OpenAiService} with all required collaborators.
     *
     * @param dispatch           the cluster router
     * @param protocolUtils      shared streaming and MCP tool helpers
     * @param localConfig        deployment-specific configuration
     * @param adapter            wire-format translation utility
     * @param sessionIdExtractor per-client session ID strategy
     */
    public OpenAiService(ClusterService dispatch, ProtocolUtils protocolUtils, LocalConfig localConfig,
                          FormatAdapter adapter,
                          SessionIdExtractor sessionIdExtractor) {
        this.dispatch           = dispatch;
        this.adapter            = adapter;
        this.sessionIdExtractor = sessionIdExtractor;
        this.protocolUtils        = protocolUtils;
        this.localConfig        = localConfig;
    }

    // ── Entry points ──────────────────────────────────────────────────────────

    /**
     * Handles {@code POST /v1/chat/completions}.
     *
     * <p>Extracts the prompt, model hint, and session ID from the request, then either:</p>
     * <ul>
     *   <li>Dispatches to a specialist agent ({@code plan/code/review/rag}) and wraps the
     *       synchronous result as a single SSE event sequence if {@code stream=true}; or</li>
     *   <li>Streams the response token-by-token from Ollama via SSE if the model maps to
     *       {@code "fast"} or is unknown; or</li>
     *   <li>Returns a plain non-streaming {@link ResponseEntity} when {@code stream=false}.</li>
     * </ul>
     *
     * @param body the parsed JSON request body
     * @param req  the incoming HTTP request (used for session ID extraction)
     * @return a {@link ResponseEntity} for non-streaming, or an {@link SseEmitter} for streaming
     */
    public Object handleChatCompletions(JsonNode body, HttpServletRequest req) {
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

    /**
     * Handles {@code GET /v1/models}.
     *
     * @return the cluster model catalogue wrapped in an OpenAI-format {@code "list"} response
     */
    public ResponseEntity<ObjectNode> handleListModels() {
        return ResponseEntity.ok(adapter.buildModelsList());
    }

    // ── Streaming — from Ollama ───────────────────────────────────────────────

    private void streamOllamaToOpenAiSse(String prompt, String modelHint,
                                          SseEmitter emitter) throws Exception {
        String chatId  = chatId();
        String display = display(modelHint);
        long created   = Instant.now().getEpochSecond();

        emitChunk(emitter, chatId, display, created, "assistant", "", null);

        protocolUtils.ollamaStream(prompt, (text, done) -> {
            if (!done && !text.isEmpty())
                emitChunk(emitter, chatId, display, created, null, text, null);
        });

        emitChunk(emitter, chatId, display, created, null, "", "stop");
        emitter.send(SseEmitter.event().data("[DONE]"));
    }

    // ── Streaming — wrapping a synchronous response ───────────────────────────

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

    // ── SSE helpers ───────────────────────────────────────────────────────────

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
        SseEmitter emitter = new SseEmitter(localConfig.getDefaultModelTimeoutMs());
        CompletableFuture.runAsync(() -> {
            try { task.run(emitter); emitter.complete(); }
            catch (Exception e) { emitter.completeWithError(e); }
        });
        return emitter;
    }

    @FunctionalInterface
    private interface SseTask { void run(SseEmitter emitter) throws Exception; }

    private String display(String modelHint) {
        return (modelHint != null && !modelHint.isBlank()) ? modelHint : localConfig.getDefaultModelName();
    }

    private static String chatId() {
        return "chatcmpl-" + UUID.randomUUID().toString().replace("-", "").substring(0, 24);
    }

    private static String sid(String sessionId) {
        return (sessionId != null) ? sessionId : UUID.randomUUID().toString();
    }
}
