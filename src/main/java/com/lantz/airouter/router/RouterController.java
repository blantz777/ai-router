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
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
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
            You are a helpful general-purpose assistant. Answer the user's question directly and thoroughly.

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
    private final com.lantz.airouter.tools.ClusterTools clusterTools;
    private final FormatAdapter adapter;
    private final SessionIdExtractor sessionIdExtractor;
    private final ObjectMapper mapper = new ObjectMapper();

    public RouterController(PlannerAgent plannerAgent,
                            CoderAgent coderAgent,
                            Critic1Agent critic1Agent,
                            Critic2Agent critic2Agent,
                            RagAgent ragAgent,
                            FastAgent fastAgent,
                            com.lantz.airouter.tools.ClusterTools clusterTools,
                            FormatAdapter adapter,
                            SessionIdExtractor sessionIdExtractor) {
        this.plannerAgent = plannerAgent;
        this.coderAgent = coderAgent;
        this.critic1Agent = critic1Agent;
        this.critic2Agent = critic2Agent;
        this.ragAgent = ragAgent;
        this.fastAgent = fastAgent;
        this.clusterTools = clusterTools;
        this.adapter = adapter;
        this.sessionIdExtractor = sessionIdExtractor;
    }

    // ── OpenAI format ──────────────────────────────────────────────────────

    @PostMapping(value = "/v1/chat/completions",
                 consumes = MediaType.APPLICATION_JSON_VALUE)
    public Object openAiChat(@RequestBody JsonNode body, HttpServletRequest req) {
        String prompt    = adapter.extractPrompt(body, FormatAdapter.Format.OPENAI);
        String model     = adapter.extractModel(body);
        String convId    = adapter.extractConversationId(body);
        String apiKey    = req.getHeader("Authorization");
        String sessionId = sessionIdExtractor.extract(req, convId, apiKey);
        boolean stream   = body.path("stream").asBoolean(false);

        String specialistCategory = resolveSpecialistCategory(model);

        if (stream) {
            long timeoutMs = parseTimeoutSecs(fastModelTimeout, 180) * 1000;
            SseEmitter emitter = new SseEmitter(timeoutMs);
            if (specialistCategory != null) {
                String sid = (sessionId != null) ? sessionId : UUID.randomUUID().toString();
                String response = routeByCategory(specialistCategory, sid, prompt);
                CompletableFuture.runAsync(() -> {
                    try { writeOpenAiSse(response, model, emitter); emitter.complete(); }
                    catch (Exception e) { emitter.completeWithError(e); }
                });
            } else {
                String capturedPrompt = prompt;
                CompletableFuture.runAsync(() -> {
                    try { streamOllamaToOpenAiSse(capturedPrompt, model, emitter); emitter.complete(); }
                    catch (Exception e) { emitter.completeWithError(e); }
                });
            }
            return emitter;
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
    public Object anthropicMessages(@RequestBody JsonNode body, HttpServletRequest req) {
        // Strip Claude Code's <system-reminder> injections before the prompt reaches
        // any model — they bloat the prompt to 20 KB+, overflow numCtx, and cause the
        // model to produce near-empty responses that beat the real response to the client.
        String prompt    = stripSystemReminders(adapter.extractPrompt(body, FormatAdapter.Format.ANTHROPIC));
        String model     = adapter.extractModel(body);
        String apiKey    = req.getHeader("x-api-key");
        String sessionId = sessionIdExtractor.extract(req, null, apiKey);
        boolean stream   = body.path("stream").asBoolean(false);

        String specialistCategory = resolveSpecialistCategory(model);

        if (stream) {
            long timeoutMs = parseTimeoutSecs(fastModelTimeout, 180) * 1000;
            SseEmitter emitter = new SseEmitter(timeoutMs);
            if (specialistCategory != null) {
                String sid = (sessionId != null) ? sessionId : UUID.randomUUID().toString();
                String response = routeByCategory(specialistCategory, sid, prompt);
                CompletableFuture.runAsync(() -> {
                    try { writeAnthropicSse(response, model, emitter); emitter.complete(); }
                    catch (Exception e) { emitter.completeWithError(e); }
                });
            } else {
                String capturedPrompt = prompt;
                CompletableFuture.runAsync(() -> {
                    try { streamOllamaToAnthropicSse(capturedPrompt, model, emitter); emitter.complete(); }
                    catch (Exception e) { emitter.completeWithError(e); }
                });
            }
            return emitter;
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
                log.info("Routing: model='{}' → category='{}' session={}", modelHint, category, sid);
                return routeByCategory(category, sid, prompt);
            }
            if (category == null && registryLogMisses) {
                log.info("Registry miss for model='{}' — routing to FastAgent session={}", modelHint, sid);
            }
        }

        log.info("Routing: → FastAgent (qwen2.5:7b @ {}) session={}", fastModelUrl, sid);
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
        log.info("Dispatch: category='{}' → agent={} session={}",
                category, agentLabel(category), sid);
        long t = System.currentTimeMillis();
        String result = switch (category) {
            case "code"   -> coderAgent.code(sid, prompt);
            case "plan"   -> plannerAgent.plan(sid, prompt);
            case "review" -> parallelCriticReview(sid, prompt);
            case "rag"    -> ragAgent.answer(sid, prompt);
            default       -> fastAgent.chat(sid, prompt);
        };
        log.info("Dispatch: category='{}' completed in {}ms session={}",
                category, System.currentTimeMillis() - t, sid);
        return result;
    }

    private String agentLabel(String category) {
        return switch (category) {
            case "plan"   -> "PlannerAgent (llama3:70b @ 10.0.1.250:11434)";
            case "code"   -> "CoderAgent (qwen2.5-coder:32b @ 10.0.1.248:11434)";
            case "review" -> "Critic1+2 (mistral:7b @ 10.0.1.252 | deepseek-coder:6.7b @ 10.0.1.253)";
            case "rag"    -> "RagAgent (qwen2.5:7b + Qdrant @ 10.0.0.254:6334)";
            default       -> "FastAgent (qwen2.5:7b @ 10.0.1.251:11434)";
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

    // ── Streaming helpers (SseEmitter) ───────────────────────────────────

    /**
     * Proxies Ollama's /api/chat stream and emits Anthropic SSE events in real time.
     * Runs on a CompletableFuture thread; SseEmitter delivers events to the client.
     */
    private void streamOllamaToAnthropicSse(String prompt, String modelHint,
                                             SseEmitter emitter) throws Exception {
        String msgId   = "msg_" + UUID.randomUUID().toString().replace("-", "").substring(0, 24);
        String display = (modelHint != null && !modelHint.isBlank()) ? modelHint : fastModelName;

        ObjectNode messageStart = mapper.createObjectNode();
        messageStart.put("type", "message_start");
        ObjectNode msg = messageStart.putObject("message");
        msg.put("id", msgId).put("type", "message").put("role", "assistant").put("model", display);
        msg.putNull("stop_reason").putNull("stop_sequence").putArray("content");
        msg.putObject("usage").put("input_tokens", 0).put("output_tokens", 1);
        emitSse(emitter, "message_start", messageStart);

        ObjectNode blockStart = mapper.createObjectNode();
        blockStart.put("type", "content_block_start").put("index", 0);
        blockStart.putObject("content_block").put("type", "text").put("text", "");
        emitSse(emitter, "content_block_start", blockStart);

        emitSse(emitter, "ping", mapper.createObjectNode().put("type", "ping"));

        // ── Image generation pre-dispatch ──────────────────────────────────
        // The router cannot pass tools to qwen2.5:7b via Ollama (it produces empty
        // output when tools are present). Instead, detect image requests by keyword
        // and invoke generateImage() directly before streaming the narration.
        // The prompt is already stripped of <system-reminder> blocks at this point.
        final String streamPrompt;
        if (isImageRequest(prompt)) {
            log.info("streamOllamaToAnthropicSse: image request detected, calling generateImage");
            String imageResult;
            try {
                imageResult = clusterTools.generateImage(prompt);
            } catch (Exception e) {
                imageResult = "Image generation failed: " + e.getMessage();
                log.error("streamOllamaToAnthropicSse: generateImage failed", e);
            }
            streamPrompt = "The user asked: " + prompt + "\n\n"
                    + "Result: " + imageResult + "\n\n"
                    + "Briefly confirm what was created and where the file was saved.";
        } else {
            streamPrompt = prompt;
        }

        int outputTokens = ollamaStream(streamPrompt, (text, done) -> {
            if (!done && !text.isEmpty()) {
                ObjectNode delta = mapper.createObjectNode();
                delta.put("type", "content_block_delta").put("index", 0);
                delta.putObject("delta").put("type", "text_delta").put("text", text);
                emitSse(emitter, "content_block_delta", delta);
            }
        });

        emitSse(emitter, "content_block_stop",
                mapper.createObjectNode().put("type", "content_block_stop").put("index", 0));

        ObjectNode msgDelta = mapper.createObjectNode();
        msgDelta.put("type", "message_delta");
        msgDelta.putObject("delta").put("stop_reason", "end_turn").putNull("stop_sequence");
        msgDelta.putObject("usage").put("output_tokens", outputTokens);
        emitSse(emitter, "message_delta", msgDelta);

        emitSse(emitter, "message_stop", mapper.createObjectNode().put("type", "message_stop"));
    }

    /**
     * Returns true when the (already-stripped) prompt is clearly an image generation request.
     * Requires both an action verb AND a visual-output noun so phrases like
     * "generate a plan" or "draw up a contract" are not matched.
     */
    static boolean isImageRequest(String prompt) {
        if (prompt == null || prompt.isBlank()) return false;
        String lower = prompt.toLowerCase();
        boolean hasVerb = lower.contains("generate") || lower.contains("create")
                || lower.contains("draw")  || lower.contains("make")
                || lower.contains("paint") || lower.contains("render")
                || lower.contains("produce");
        boolean hasNoun = lower.contains("image")        || lower.contains("picture")
                || lower.contains("photo")       || lower.contains("photograph")
                || lower.contains("illustration") || lower.contains("artwork")
                || lower.contains("painting")    || lower.contains("drawing")
                || lower.contains("portrait")    || lower.contains("landscape");
        return hasVerb && hasNoun;
    }

    /** Wraps a synchronous specialist response as Anthropic SSE. */
    private void writeAnthropicSse(String response, String modelHint,
                                    SseEmitter emitter) throws IOException {
        String msgId   = "msg_" + UUID.randomUUID().toString().replace("-", "").substring(0, 24);
        String display = (modelHint != null && !modelHint.isBlank()) ? modelHint : fastModelName;

        ObjectNode messageStart = mapper.createObjectNode();
        messageStart.put("type", "message_start");
        ObjectNode msg = messageStart.putObject("message");
        msg.put("id", msgId).put("type", "message").put("role", "assistant").put("model", display);
        msg.putNull("stop_reason").putNull("stop_sequence").putArray("content");
        msg.putObject("usage").put("input_tokens", 0).put("output_tokens", 1);
        emitSse(emitter, "message_start", messageStart);

        ObjectNode blockStart = mapper.createObjectNode();
        blockStart.put("type", "content_block_start").put("index", 0);
        blockStart.putObject("content_block").put("type", "text").put("text", "");
        emitSse(emitter, "content_block_start", blockStart);

        emitSse(emitter, "ping", mapper.createObjectNode().put("type", "ping"));

        ObjectNode delta = mapper.createObjectNode();
        delta.put("type", "content_block_delta").put("index", 0);
        delta.putObject("delta").put("type", "text_delta").put("text", response);
        emitSse(emitter, "content_block_delta", delta);

        emitSse(emitter, "content_block_stop",
                mapper.createObjectNode().put("type", "content_block_stop").put("index", 0));

        ObjectNode msgDelta = mapper.createObjectNode();
        msgDelta.put("type", "message_delta");
        msgDelta.putObject("delta").put("stop_reason", "end_turn").putNull("stop_sequence");
        msgDelta.putObject("usage").put("output_tokens", response.length() / 4);
        emitSse(emitter, "message_delta", msgDelta);

        emitSse(emitter, "message_stop", mapper.createObjectNode().put("type", "message_stop"));
    }

    /** Proxies Ollama's /api/chat stream as OpenAI SSE events. */
    private void streamOllamaToOpenAiSse(String prompt, String modelHint,
                                          SseEmitter emitter) throws Exception {
        String chatId  = "chatcmpl-" + UUID.randomUUID().toString().replace("-", "").substring(0, 24);
        String display = (modelHint != null && !modelHint.isBlank()) ? modelHint : fastModelName;
        long created   = Instant.now().getEpochSecond();

        emitOpenAiChunk(emitter, chatId, display, created, "assistant", "", null);

        final String streamPrompt;
        if (isImageRequest(prompt)) {
            log.info("streamOllamaToOpenAiSse: image request detected, calling generateImage");
            String imageResult;
            try {
                imageResult = clusterTools.generateImage(prompt);
            } catch (Exception e) {
                imageResult = "Image generation failed: " + e.getMessage();
                log.error("streamOllamaToOpenAiSse: generateImage failed", e);
            }
            streamPrompt = "The user asked: " + prompt + "\n\n"
                    + "Result: " + imageResult + "\n\n"
                    + "Briefly confirm what was created and where the file was saved.";
        } else {
            streamPrompt = prompt;
        }

        ollamaStream(streamPrompt, (text, done) -> {
            if (!done && !text.isEmpty()) {
                emitOpenAiChunk(emitter, chatId, display, created, null, text, null);
            }
        });

        emitOpenAiChunk(emitter, chatId, display, created, null, "", "stop");
        emitter.send(SseEmitter.event().data("[DONE]"));
    }

    /** Wraps a synchronous specialist response as OpenAI SSE. */
    private void writeOpenAiSse(String response, String modelHint,
                                  SseEmitter emitter) throws IOException {
        String chatId  = "chatcmpl-" + UUID.randomUUID().toString().replace("-", "").substring(0, 24);
        String display = (modelHint != null && !modelHint.isBlank()) ? modelHint : fastModelName;
        long created   = Instant.now().getEpochSecond();

        emitOpenAiChunk(emitter, chatId, display, created, "assistant", "", null);
        emitOpenAiChunk(emitter, chatId, display, created, null, response, null);
        emitOpenAiChunk(emitter, chatId, display, created, null, "", "stop");
        emitter.send(SseEmitter.event().data("[DONE]"));
    }

    // ── Low-level Ollama stream reader ────────────────────────────────────

    @FunctionalInterface
    private interface ChunkHandler {
        void handle(String text, boolean done) throws IOException;
    }

    /**
     * Removes {@code <system-reminder>…</system-reminder>} blocks that Claude Code
     * prepends to every user message (CLAUDE.md content, skill lists, date, etc.).
     * These are meta-instructions for Claude's own processing — not user content
     * the router's model needs to see.  Leaving them in produces 19 KB+ prompts that
     * overflow numCtx=8192, causing the model to emit near-empty responses that arrive
     * before the clean parallel request and terminate the Claude Code session early.
     */
    /**
     * Strips Claude Code injection blocks from the prompt before it reaches any model.
     * Claude Code wraps its own meta-content in several tag patterns:
     *   <system-reminder>…</system-reminder>  — CLAUDE.md content, skill lists, date
     *   <session>…</session>                  — session context wrapper
     * These are internal to Claude Code's agent loop and must not be forwarded to
     * the router's models — they inflate the prompt to 20 KB+ and cause near-empty
     * responses that race ahead of the real response.
     */
    /**
     * Cleans Claude Code injection tags from the prompt before it reaches any model.
     *
     * <system-reminder>…</system-reminder> — CLAUDE.md, skill lists, date: REMOVE entirely.
     *   These are meta-instructions for Claude's own loop, not user content.
     *
     * <session>…</session> — wraps the user's actual message as session context: UNWRAP.
     *   The content inside IS the user's real request; the tags themselves are discarded.
     *   Example input:  "<session>\ngenerate a picture of a full moon\n</session>"
     *   Example output: "generate a picture of a full moon"
     */
    static String stripSystemReminders(String prompt) {
        if (prompt == null) return "";

        // Strip system-reminder blocks entirely (content is meta, not user content)
        String cleaned = prompt.replaceAll("(?s)<system-reminder>.*?</system-reminder>", "");

        // If the result is (or contains) a <session> wrapper, extract its content
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(?s)<session>(.*?)</session>").matcher(cleaned);
        if (m.find()) {
            cleaned = m.group(1);
        }

        return cleaned.replaceAll("[ \\t]+", " ").strip();
    }

    /**
     * Opens a streaming /api/chat request to Ollama, calls handler for each token,
     * and returns the total number of tokens received.
     */
    private int ollamaStream(String prompt, ChunkHandler handler) throws Exception {
        String cleanPrompt = stripSystemReminders(prompt);
        log.debug("ollamaStream: original promptLen={} cleanLen={}", prompt.length(), cleanPrompt.length());

        ObjectNode sysMsg = mapper.createObjectNode();
        sysMsg.put("role", "system").put("content", FAST_SYSTEM_MESSAGE);

        ObjectNode userMsg = mapper.createObjectNode();
        userMsg.put("role", "user").put("content", cleanPrompt);

        ArrayNode messages = mapper.createArrayNode();
        messages.add(sysMsg);
        messages.add(userMsg);

        ObjectNode options = mapper.createObjectNode();
        options.put("num_ctx", 8192);
        options.put("num_predict", 2048);

        ObjectNode body = mapper.createObjectNode();
        body.put("model", fastModelName);
        body.set("messages", messages);
        body.put("stream", true);
        body.set("options", options);

        long timeoutSecs = parseTimeoutSecs(fastModelTimeout, 180);

        // ── Request logging ────────────────────────────────────────────────
        // The streaming path bypasses LangChain4j entirely (direct java.net.http
        // call), so LangChain4j's LoggingHttpClient never sees these requests.
        // We log the key details here at INFO, and full prompt at DEBUG.
        log.info("OllamaStream → {} model={} promptLen={} numCtx=8192 numPredict=2048",
                fastModelUrl, fastModelName, prompt.length());
        log.debug("OllamaStream prompt:\n{}", prompt);

        long start = System.currentTimeMillis();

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

        log.info("OllamaStream ← {} tokens in {}ms", tokenCount, System.currentTimeMillis() - start);
        return tokenCount;
    }

    // ── SseEmitter send helpers ───────────────────────────────────────────

    /** Sends a named SSE event with pre-serialised JSON data. */
    private void emitSse(SseEmitter emitter, String event, ObjectNode data) throws IOException {
        emitter.send(SseEmitter.event()
                .name(event)
                .data(mapper.writeValueAsString(data), MediaType.APPLICATION_JSON));
    }

    private void emitOpenAiChunk(SseEmitter emitter, String id, String model, long created,
                                  String role, String content, String finishReason)
            throws IOException {
        ObjectNode delta = mapper.createObjectNode();
        if (role    != null) delta.put("role",    role);
        if (content != null) delta.put("content", content);

        ObjectNode choice = mapper.createObjectNode();
        choice.put("index", 0).set("delta", delta);
        if (finishReason != null) choice.put("finish_reason", finishReason);
        else choice.putNull("finish_reason");

        ObjectNode chunk = mapper.createObjectNode();
        chunk.put("id", id).put("object", "chat.completion.chunk")
             .put("created", created).put("model", model);
        chunk.putArray("choices").add(choice);

        emitter.send(SseEmitter.event()
                .data(mapper.writeValueAsString(chunk), MediaType.APPLICATION_JSON));
    }

    private static long parseTimeoutSecs(String value, long fallback) {
        if (value != null && value.endsWith("s")) {
            try { return Long.parseLong(value.substring(0, value.length() - 1)); }
            catch (NumberFormatException ignored) {}
        }
        return fallback;
    }
}
