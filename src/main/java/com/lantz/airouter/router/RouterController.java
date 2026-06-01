package com.lantz.airouter.router;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lantz.airouter.agents.*;
import com.lantz.airouter.memory.SessionIdExtractor;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * Single entry-point REST controller. Accepts OpenAI, Anthropic, and Ollama wire formats.
 *
 * Dispatch strategy
 * ─────────────────
 * 1. If the client sent an explicit model alias that maps to a specialist agent
 *    (plan / code / review / rag), route there directly using the synchronous
 *    LangChain4j @AiService path.
 *
 * 2. Otherwise route to FastAgent (qwen2.5:7b). For streaming requests on this
 *    path, the Ollama /api/chat stream is proxied directly and translated to
 *    the appropriate SSE format (Anthropic or OpenAI) in real time — tokens
 *    appear on the client as they are generated.
 *
 * Streaming
 * ─────────
 * Both /v1/messages (Anthropic) and /v1/chat/completions (OpenAI) detect the
 * "stream": true flag and return text/event-stream responses.
 * Specialist routes (planner, coder, critics) use synchronous inference and wrap
 * the complete result in a single SSE payload — the client format is correct even
 * if the tokens don't stream progressively.
 * The Ollama endpoint (/ollama/api/chat) handles streaming natively; OpenWebUI
 * drives that itself and we don't interfere.
 */
@RestController
public class RouterController {

    private static final Logger log = LoggerFactory.getLogger(RouterController.class);

    // ── Fast model connection details (for direct Ollama streaming proxy) ──
    @Value("${langchain4j.ollama.chat-model.base-url}")
    private String fastModelUrl;

    @Value("${langchain4j.ollama.chat-model.model-name}")
    private String fastModelName;

    @Value("${langchain4j.ollama.chat-model.timeout:180s}")
    private String fastModelTimeout;

    /**
     * System message used by FastAgent (@SystemMessage on the interface) and
     * duplicated here for the direct Ollama streaming path, which bypasses the
     * LangChain4j agent layer.  Keep in sync with FastAgent.java.
     */
    private static final String FAST_SYSTEM_MESSAGE = """
            You are a helpful general-purpose assistant. Answer the user's question directly and concisely.

            Rules:
            - Respond with your actual answer only. Never include phrases like "Here's an example of \
            how you could respond", "Here's how I would answer", or any meta-commentary about your response.
            - Do not show example responses or hypothetical responses — just give your real answer.
            - Do not describe what you are about to do; just do it.
            - Do not mention that you are an AI or a language model unless directly asked.
            """;

    // ── Registry configuration ─────────────────────────────────────────────
    @Autowired
    private Map<String, String> modelAliasRegistry;

    @Value("${registry.enabled:true}")
    private boolean registryEnabled;

    @Value("${registry.log-misses:true}")
    private boolean registryLogMisses;

    // ── Agent beans ────────────────────────────────────────────────────────
    private final PlannerAgent plannerAgent;
    private final CoderAgent coderAgent;
    private final Critic1Agent critic1Agent;
    private final Critic2Agent critic2Agent;
    private final RagAgent ragAgent;
    private final FastAgent fastAgent;
    private final FormatAdapter adapter;
    private final SessionIdExtractor sessionIdExtractor;
    private final ObjectMapper mapper = new ObjectMapper();

    public RouterController(PlannerAgent plannerAgent,
                            CoderAgent coderAgent,
                            Critic1Agent critic1Agent,
                            Critic2Agent critic2Agent,
                            RagAgent ragAgent,
                            FastAgent fastAgent,
                            FormatAdapter adapter,
                            SessionIdExtractor sessionIdExtractor) {
        this.plannerAgent = plannerAgent;
        this.coderAgent = coderAgent;
        this.critic1Agent = critic1Agent;
        this.critic2Agent = critic2Agent;
        this.ragAgent = ragAgent;
        this.fastAgent = fastAgent;
        this.adapter = adapter;
        this.sessionIdExtractor = sessionIdExtractor;
    }

    // ── OpenAI format ──────────────────────────────────────────────────────

    @PostMapping(value = "/v1/chat/completions",
                 consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> openAiChat(@RequestBody JsonNode body,
                                        HttpServletRequest req) {
        String prompt    = adapter.extractPrompt(body, FormatAdapter.Format.OPENAI);
        String model     = adapter.extractModel(body);
        String convId    = adapter.extractConversationId(body);
        String apiKey    = req.getHeader("Authorization");
        String sessionId = sessionIdExtractor.extract(req, convId, apiKey);
        boolean stream   = body.path("stream").asBoolean(false);

        String specialistCategory = resolveSpecialistCategory(model);

        if (stream) {
            if (specialistCategory != null) {
                // Specialist: compute synchronously, wrap as SSE
                String response = routeByCategory(specialistCategory, sessionId, prompt);
                return sseResponse(out -> writeOpenAiSse(response, model, true, out));
            } else {
                // FastAgent: real Ollama streaming
                return sseResponse(out -> streamOllamaToOpenAiSse(prompt, model, out));
            }
        }

        String response = dispatch(prompt, model, sessionId);
        return ResponseEntity.ok(adapter.wrapOpenAi(response, model));
    }

    /** Returns all registry keys as OpenAI-format model entries. */
    @GetMapping(value = "/v1/models", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ObjectNode> listModels() {
        ObjectNode root = mapper.createObjectNode();
        root.put("object", "list");
        ArrayNode data = mapper.createArrayNode();
        modelAliasRegistry.keySet().stream().sorted().forEach(name -> {
            ObjectNode entry = mapper.createObjectNode();
            entry.put("id", name);
            entry.put("object", "model");
            entry.put("created", 0);
            entry.put("owned_by", "private-cluster");
            data.add(entry);
        });
        root.set("data", data);
        return ResponseEntity.ok(root);
    }

    // ── Anthropic format ───────────────────────────────────────────────────

    @PostMapping(value = "/v1/messages",
                 consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> anthropicMessages(@RequestBody JsonNode body,
                                               HttpServletRequest req) {
        String prompt    = adapter.extractPrompt(body, FormatAdapter.Format.ANTHROPIC);
        String model     = adapter.extractModel(body);
        String apiKey    = req.getHeader("x-api-key");
        String sessionId = sessionIdExtractor.extract(req, null, apiKey);
        boolean stream   = body.path("stream").asBoolean(false);

        String specialistCategory = resolveSpecialistCategory(model);

        if (stream) {
            if (specialistCategory != null) {
                // Specialist: compute synchronously, wrap as SSE
                String response = routeByCategory(specialistCategory, sessionId, prompt);
                return sseResponse(out -> writeAnthropicSse(response, model, out));
            } else {
                // FastAgent: real Ollama streaming
                return sseResponse(out -> streamOllamaToAnthropicSse(prompt, model, out));
            }
        }

        String response = dispatch(prompt, model, sessionId);
        return ResponseEntity.ok(adapter.wrapAnthropic(response, model));
    }

    // ── Ollama format ──────────────────────────────────────────────────────

    @PostMapping(value = "/ollama/api/chat",
                 consumes = MediaType.APPLICATION_JSON_VALUE,
                 produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ObjectNode> ollamaChat(@RequestBody JsonNode body,
                                                  HttpServletRequest req) {
        String prompt    = adapter.extractPrompt(body, FormatAdapter.Format.OLLAMA);
        String model     = adapter.extractModel(body);
        String convId    = adapter.extractConversationId(body);
        String sessionId = sessionIdExtractor.extract(req, convId, null);

        String response = dispatch(prompt, model, sessionId);
        return ResponseEntity.ok(adapter.wrapOllama(response, model));
    }

    @GetMapping(value = "/ollama/api/tags", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ObjectNode> ollamaModelTags() {
        ObjectNode root = mapper.createObjectNode();
        ArrayNode models = mapper.createArrayNode();
        String now = Instant.now().toString();
        modelAliasRegistry.keySet().stream().sorted().forEach(name -> {
            ObjectNode entry = mapper.createObjectNode();
            entry.put("name", name);
            entry.put("model", name);
            entry.put("modified_at", now);
            entry.put("size", 0L);
            entry.put("digest", "");
            entry.set("details", mapper.createObjectNode());
            models.add(entry);
        });
        root.set("models", models);
        return ResponseEntity.ok(root);
    }

    // ── Core dispatch ──────────────────────────────────────────────────────

    private String dispatch(String prompt, String modelHint, String sessionId) {
        final String sid = (sessionId != null) ? sessionId : UUID.randomUUID().toString();

        if (registryEnabled && modelHint != null) {
            String category = modelAliasRegistry.get(modelHint.toLowerCase());
            if (category != null && !category.equals("fast")) {
                log.debug("Registry hit: '{}' → '{}' (session={})", modelHint, category, sid);
                return routeByCategory(category, sid, prompt);
            }
            if (category == null && registryLogMisses) {
                log.info("Registry miss for model '{}' — falling through to FastAgent", modelHint);
            }
        }

        log.debug("Routing to FastAgent. session={}", sid);
        return fastAgent.chat(sid, prompt);
    }

    /**
     * Returns the specialist category for a model hint if the registry maps it to
     * plan/code/review/rag, or null if it should go to FastAgent.
     */
    private String resolveSpecialistCategory(String modelHint) {
        if (!registryEnabled || modelHint == null) return null;
        String category = modelAliasRegistry.get(modelHint.toLowerCase());
        return (category != null && !category.equals("fast")) ? category : null;
    }

    private String routeByCategory(String category, String sid, String prompt) {
        return switch (category) {
            case "code"   -> coderAgent.code(sid, prompt);
            case "plan"   -> plannerAgent.plan(sid, prompt);
            case "review" -> parallelCriticReview(sid, prompt);
            case "rag"    -> ragAgent.answer(sid, prompt);
            default       -> fastAgent.chat(sid, prompt);
        };
    }

    String parallelCriticReview(String sessionId, String code) {
        CompletableFuture<String> c1 = CompletableFuture.supplyAsync(
                () -> critic1Agent.review(sessionId, code));
        CompletableFuture<String> c2 = CompletableFuture.supplyAsync(
                () -> critic2Agent.review(sessionId, code));
        return """
                ## Critic 1 — Correctness & Bug Review

                %s

                ---

                ## Critic 2 — Design Quality & Security Review

                %s
                """.formatted(c1.join(), c2.join());
    }

    // ── Streaming helpers ─────────────────────────────────────────────────

    /** Wraps a StreamWriter in a text/event-stream ResponseEntity. */
    private ResponseEntity<StreamingResponseBody> sseResponse(StreamWriter writer) {
        StreamingResponseBody body = out -> {
            try {
                writer.write(out);
            } catch (Exception e) {
                log.error("SSE stream error: {}", e.getMessage(), e);
            }
        };
        return ResponseEntity.ok()
                .contentType(MediaType.TEXT_EVENT_STREAM)
                .body(body);
    }

    @FunctionalInterface
    private interface StreamWriter {
        void write(OutputStream out) throws Exception;
    }

    /**
     * Proxies Ollama's /api/chat stream and translates each chunk to the
     * Anthropic SSE format (event: content_block_delta / text_delta).
     */
    private void streamOllamaToAnthropicSse(String prompt, String modelHint,
                                             OutputStream out) throws Exception {
        String msgId   = "msg_" + UUID.randomUUID().toString().replace("-", "").substring(0, 24);
        String display = (modelHint != null && !modelHint.isBlank()) ? modelHint : fastModelName;

        // ── Anthropic SSE preamble ──────────────────────────────────────────
        ObjectNode messageStart = mapper.createObjectNode();
        messageStart.put("type", "message_start");
        ObjectNode msg = messageStart.putObject("message");
        msg.put("id", msgId);
        msg.put("type", "message");
        msg.put("role", "assistant");
        msg.put("model", display);
        msg.putNull("stop_reason");
        msg.putNull("stop_sequence");
        msg.putArray("content");
        msg.putObject("usage").put("input_tokens", 0).put("output_tokens", 1);
        writeSse(out, "message_start", messageStart);

        ObjectNode blockStart = mapper.createObjectNode();
        blockStart.put("type", "content_block_start");
        blockStart.put("index", 0);
        blockStart.putObject("content_block").put("type", "text").put("text", "");
        writeSse(out, "content_block_start", blockStart);

        writeSse(out, "ping", mapper.createObjectNode().put("type", "ping"));

        // ── Stream from Ollama ──────────────────────────────────────────────
        int outputTokens = ollamaStream(prompt, (text, done) -> {
            if (!done && !text.isEmpty()) {
                ObjectNode delta = mapper.createObjectNode();
                delta.put("type", "content_block_delta");
                delta.put("index", 0);
                delta.putObject("delta").put("type", "text_delta").put("text", text);
                writeSse(out, "content_block_delta", delta);
            }
        });

        // ── Anthropic SSE epilogue ──────────────────────────────────────────
        writeSse(out, "content_block_stop",
                mapper.createObjectNode().put("type", "content_block_stop").put("index", 0));

        ObjectNode msgDelta = mapper.createObjectNode();
        msgDelta.put("type", "message_delta");
        msgDelta.putObject("delta").put("stop_reason", "end_turn").putNull("stop_sequence");
        msgDelta.putObject("usage").put("output_tokens", outputTokens);
        writeSse(out, "message_delta", msgDelta);

        writeSse(out, "message_stop", mapper.createObjectNode().put("type", "message_stop"));
        out.flush();
    }

    /**
     * Wraps a complete (synchronous) response as Anthropic SSE — used for
     * specialist routes where the full response is computed before streaming.
     */
    private void writeAnthropicSse(String response, String modelHint,
                                    OutputStream out) throws IOException {
        String msgId   = "msg_" + UUID.randomUUID().toString().replace("-", "").substring(0, 24);
        String display = (modelHint != null && !modelHint.isBlank()) ? modelHint : fastModelName;

        ObjectNode messageStart = mapper.createObjectNode();
        messageStart.put("type", "message_start");
        ObjectNode msg = messageStart.putObject("message");
        msg.put("id", msgId).put("type", "message").put("role", "assistant").put("model", display);
        msg.putNull("stop_reason").putNull("stop_sequence").putArray("content");
        msg.putObject("usage").put("input_tokens", 0).put("output_tokens", 1);
        writeSse(out, "message_start", messageStart);

        ObjectNode blockStart = mapper.createObjectNode();
        blockStart.put("type", "content_block_start").put("index", 0);
        blockStart.putObject("content_block").put("type", "text").put("text", "");
        writeSse(out, "content_block_start", blockStart);

        writeSse(out, "ping", mapper.createObjectNode().put("type", "ping"));

        // Send the full response as a single delta
        ObjectNode delta = mapper.createObjectNode();
        delta.put("type", "content_block_delta").put("index", 0);
        delta.putObject("delta").put("type", "text_delta").put("text", response);
        writeSse(out, "content_block_delta", delta);

        writeSse(out, "content_block_stop",
                mapper.createObjectNode().put("type", "content_block_stop").put("index", 0));

        ObjectNode msgDelta = mapper.createObjectNode();
        msgDelta.put("type", "message_delta");
        msgDelta.putObject("delta").put("stop_reason", "end_turn").putNull("stop_sequence");
        msgDelta.putObject("usage").put("output_tokens", response.length() / 4);
        writeSse(out, "message_delta", msgDelta);

        writeSse(out, "message_stop", mapper.createObjectNode().put("type", "message_stop"));
        out.flush();
    }

    /**
     * Proxies Ollama's /api/chat stream and translates each chunk to the
     * OpenAI SSE format (data: {"choices":[{"delta":{"content":"..."}}]}).
     */
    private void streamOllamaToOpenAiSse(String prompt, String modelHint,
                                          OutputStream out) throws Exception {
        String chatId  = "chatcmpl-" + UUID.randomUUID().toString().replace("-", "").substring(0, 24);
        String display = (modelHint != null && !modelHint.isBlank()) ? modelHint : fastModelName;
        long created   = Instant.now().getEpochSecond();

        // Role delta (first chunk)
        writeOpenAiChunk(out, chatId, display, created, "assistant", "", null);

        ollamaStream(prompt, (text, done) -> {
            if (!done && !text.isEmpty()) {
                writeOpenAiChunk(out, chatId, display, created, null, text, null);
            }
        });

        writeOpenAiChunk(out, chatId, display, created, null, "", "stop");
        out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    /**
     * Wraps a complete response as OpenAI SSE — used for specialist routes.
     */
    private void writeOpenAiSse(String response, String modelHint, boolean done,
                                  OutputStream out) throws IOException {
        String chatId  = "chatcmpl-" + UUID.randomUUID().toString().replace("-", "").substring(0, 24);
        String display = (modelHint != null && !modelHint.isBlank()) ? modelHint : fastModelName;
        long created   = Instant.now().getEpochSecond();

        writeOpenAiChunk(out, chatId, display, created, "assistant", "", null);
        writeOpenAiChunk(out, chatId, display, created, null, response, null);
        writeOpenAiChunk(out, chatId, display, created, null, "", "stop");
        out.write("data: [DONE]\n\n".getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    // ── Low-level Ollama stream reader ────────────────────────────────────

    @FunctionalInterface
    private interface ChunkHandler {
        void handle(String text, boolean done) throws IOException;
    }

    /**
     * Opens a streaming /api/chat request to Ollama, calls handler for each token,
     * and returns the total number of tokens received.
     */
    private int ollamaStream(String prompt, ChunkHandler handler) throws Exception {
        ObjectNode sysMsg = mapper.createObjectNode();
        sysMsg.put("role", "system").put("content", FAST_SYSTEM_MESSAGE);

        ObjectNode userMsg = mapper.createObjectNode();
        userMsg.put("role", "user").put("content", prompt);

        ArrayNode messages = mapper.createArrayNode();
        messages.add(sysMsg);
        messages.add(userMsg);

        ObjectNode options = mapper.createObjectNode();
        options.put("num_ctx", 8192);
        options.put("num_predict", 512);

        ObjectNode body = mapper.createObjectNode();
        body.put("model", fastModelName);
        body.set("messages", messages);
        body.put("stream", true);
        body.set("options", options);

        long timeoutSecs = parseTimeoutSecs(fastModelTimeout, 180);

        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(fastModelUrl + "/api/chat"))
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(timeoutSecs))
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)))
                .build();

        HttpResponse<InputStream> response = client.send(request,
                HttpResponse.BodyHandlers.ofInputStream());

        if (response.statusCode() != 200) {
            throw new IllegalStateException("Ollama returned HTTP " + response.statusCode());
        }

        int tokenCount = 0;
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) continue;
                try {
                    JsonNode chunk = mapper.readTree(line);
                    boolean done   = chunk.path("done").asBoolean(false);
                    String text    = chunk.path("message").path("content").asText("");
                    if (!done && !text.isEmpty()) tokenCount++;
                    handler.handle(text, done);
                } catch (Exception e) {
                    log.warn("SSE: failed to parse Ollama chunk: {}", e.getMessage());
                }
            }
        }
        return tokenCount;
    }

    // ── SSE write helpers ─────────────────────────────────────────────────

    private void writeSse(OutputStream out, String event, ObjectNode data) throws IOException {
        String s = "event: " + event + "\ndata: " + mapper.writeValueAsString(data) + "\n\n";
        out.write(s.getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    private void writeOpenAiChunk(OutputStream out, String id, String model, long created,
                                   String role, String content, String finishReason)
            throws IOException {
        ObjectNode delta = mapper.createObjectNode();
        if (role    != null) delta.put("role",    role);
        if (content != null) delta.put("content", content);

        ObjectNode choice = mapper.createObjectNode();
        choice.put("index", 0);
        choice.set("delta", delta);
        if (finishReason != null) choice.put("finish_reason", finishReason);
        else choice.putNull("finish_reason");

        ObjectNode chunk = mapper.createObjectNode();
        chunk.put("id",      id);
        chunk.put("object",  "chat.completion.chunk");
        chunk.put("created", created);
        chunk.put("model",   model);
        chunk.putArray("choices").add(choice);

        out.write(("data: " + mapper.writeValueAsString(chunk) + "\n\n")
                .getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    private static long parseTimeoutSecs(String value, long fallback) {
        if (value != null && value.endsWith("s")) {
            try { return Long.parseLong(value.substring(0, value.length() - 1)); }
            catch (NumberFormatException ignored) {}
        }
        return fallback;
    }
}
