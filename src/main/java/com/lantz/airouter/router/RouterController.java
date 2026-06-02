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
        String prompt    = adapter.extractPrompt(body, FormatAdapter.Format.ANTHROPIC);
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

        int outputTokens = ollamaStream(prompt, (text, done) -> {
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

        ollamaStream(prompt, (text, done) -> {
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
     * Entry point: builds the initial system+user message list, attaches the
     * generateImage tool definition, and delegates to ollamaStreamWithMessages().
     */
    private int ollamaStream(String prompt, ChunkHandler handler) throws Exception {
        ArrayNode messages = mapper.createArrayNode();
        messages.add(mapper.createObjectNode()
                .put("role", "system").put("content", FAST_SYSTEM_MESSAGE));
        messages.add(mapper.createObjectNode()
                .put("role", "user").put("content", prompt));

        return ollamaStreamWithMessages(messages, buildImageToolDefinition(), handler);
    }

    /**
     * Core streaming method. Sends messages (and optional tools) to Ollama,
     * calls the handler for every text token, and handles tool calls:
     *
     *  1. If the final "done" chunk contains tool_calls, the tool is executed
     *     synchronously, the result is appended to the message list, and a
     *     second streaming request is made to produce the final answer.
     *  2. The follow-up request is sent WITHOUT tools to prevent recursive calls.
     *
     * Only generateImage is supported as a streaming tool call; the pipeline
     * tools (deepCodeReview, generateWithPlan, reviewDirectory) are MCP-only.
     */
    private int ollamaStreamWithMessages(ArrayNode messages, ArrayNode tools,
                                          ChunkHandler handler) throws Exception {
        ObjectNode body = mapper.createObjectNode();
        body.put("model", fastModelName);
        body.set("messages", messages);
        body.put("stream", true);
        body.putObject("options").put("num_ctx", 8192).put("num_predict", 2048);
        if (tools != null) body.set("tools", tools);

        long timeoutSecs = parseTimeoutSecs(fastModelTimeout, 180);
        boolean withTools = tools != null;

        log.info("OllamaStream → {} model={} promptLen={} tools={}",
                fastModelUrl, fastModelName,
                messages.get(messages.size() - 1).path("content").asText("").length(),
                withTools);
        log.debug("OllamaStream messages:\n{}", messages);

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

        HttpResponse<InputStream> ollamaResponse = client.send(request,
                HttpResponse.BodyHandlers.ofInputStream());
        if (ollamaResponse.statusCode() != 200) {
            throw new IllegalStateException("Ollama returned HTTP " + ollamaResponse.statusCode());
        }

        int tokenCount = 0;
        JsonNode doneMessage = null;   // the final message node from the done=true chunk

        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(ollamaResponse.body(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) continue;
                try {
                    JsonNode chunk = mapper.readTree(line);
                    boolean done  = chunk.path("done").asBoolean(false);
                    String text   = chunk.path("message").path("content").asText("");

                    if (done) {
                        doneMessage = chunk.path("message");
                    } else if (!text.isEmpty()) {
                        tokenCount++;
                        handler.handle(text, false);
                    }
                } catch (Exception e) {
                    log.warn("OllamaStream: failed to parse chunk: {}", e.getMessage());
                }
            }
        }

        log.info("OllamaStream ← {} tokens in {}ms doneMessage={}",
                tokenCount, System.currentTimeMillis() - start,
                doneMessage != null ? doneMessage.toString() : "null");

        // ── Tool call handling ─────────────────────────────────────────────
        // Ollama may represent the tool call in either:
        //   a) message.tool_calls array (structured — preferred)
        //   b) message.content as raw text containing <tool_call>...</tool_call> or JSON
        JsonNode toolCalls = null;
        if (doneMessage != null) {
            JsonNode tc = doneMessage.path("tool_calls");
            if (!tc.isMissingNode() && tc.isArray() && !tc.isEmpty()) {
                toolCalls = tc;
            } else {
                // Fallback: some Ollama versions stream the call inside content text
                String content = doneMessage.path("content").asText("");
                if (content.contains("generateImage") || content.contains("generate_image")) {
                    log.warn("OllamaStream: tool call found in content text, not tool_calls field. content={}", content);
                    // Still log so we can see it — tool execution below won't fire without structured data
                }
            }
        }

        if (toolCalls != null) {
            for (JsonNode toolCall : toolCalls) {
                String toolName = toolCall.path("function").path("name").asText();
                if (!"generateImage".equals(toolName)) {
                    log.warn("OllamaStream: unexpected tool call '{}' — ignored", toolName);
                    continue;
                }

                // Arguments may arrive as a JSON object or an escaped JSON string
                JsonNode argsNode = toolCall.path("function").path("arguments");
                String imagePrompt;
                if (argsNode.isTextual()) {
                    imagePrompt = mapper.readTree(argsNode.asText()).path("prompt").asText();
                } else {
                    imagePrompt = argsNode.path("prompt").asText();
                }

                log.info("OllamaStream: tool call generateImage(\"{}\")", imagePrompt);
                String toolResult;
                try {
                    toolResult = clusterTools.generateImage(imagePrompt);
                } catch (Exception e) {
                    toolResult = "Image generation failed: " + e.getMessage();
                    log.error("OllamaStream: generateImage failed", e);
                }

                // Append the assistant tool-call message and the tool result to messages
                ArrayNode followUp = messages.deepCopy();

                ObjectNode assistantMsg = mapper.createObjectNode();
                assistantMsg.put("role", "assistant").put("content", "");
                assistantMsg.set("tool_calls", toolCalls);
                followUp.add(assistantMsg);

                ObjectNode toolResultMsg = mapper.createObjectNode();
                toolResultMsg.put("role", "tool").put("content", toolResult);
                followUp.add(toolResultMsg);

                // Second streaming pass — no tools (avoids infinite loop)
                tokenCount += ollamaStreamWithMessages(followUp, null, handler);
            }
        }

        return tokenCount;
    }

    /**
     * Builds the Ollama tool definition for generateImage.
     * Mirrors the @Tool / @P annotations on ClusterTools.generateImage().
     */
    private ArrayNode buildImageToolDefinition() {
        ObjectNode promptParam = mapper.createObjectNode()
                .put("type", "string")
                .put("description", "Detailed description of the image to generate — " +
                        "subject, style, mood, colours, composition.");

        ObjectNode properties = mapper.createObjectNode();
        properties.set("prompt", promptParam);

        ObjectNode parameters = mapper.createObjectNode()
                .put("type", "object");
        parameters.set("properties", properties);
        parameters.putArray("required").add("prompt");

        ObjectNode function = mapper.createObjectNode()
                .put("name", "generateImage")
                .put("description", "Generate a visual image or picture from a text description " +
                        "using the local Ollama image model on the M4 Mini. " +
                        "Use ONLY when the user explicitly asks to create, draw, generate, or " +
                        "visualise a visual image or picture.");
        function.set("parameters", parameters);

        ObjectNode tool = mapper.createObjectNode().put("type", "function");
        tool.set("function", function);

        return mapper.createArrayNode().add(tool);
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
