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
 *    (plan / code / review / rag), route there directly.  The user chose that model
 *    for a reason and the specialist is better suited for the task.
 *
 * 2. Otherwise send to FastAgent (llama3.2:8b).  FastAgent has ClusterTools wired in
 *    via @Tool, so its LLM reads the tool descriptions and decides autonomously whether
 *    to call generateImage, deepCodeReview, generateWithPlan, reviewDirectory, or just
 *    chat.  No keyword matching or classifier inference required.
 *
 * Why specialist agents still exist
 * ──────────────────────────────────
 * llama3:70b (Planner), qwen2.5-coder:32b (Coder), mistral:7b / deepseek-coder:6.7b
 * (Critics) are larger or more domain-specific models.  When a client explicitly
 * requests them by alias they produce better results than llama3.2:8b for their
 * respective tasks.  They do NOT support the Ollama tools API, so ClusterTools is
 * not wired into them.
 */
@RestController
public class RouterController {

    private static final Logger log = LoggerFactory.getLogger(RouterController.class);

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
                 consumes = MediaType.APPLICATION_JSON_VALUE,
                 produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ObjectNode> openAiChat(@RequestBody JsonNode body,
                                                  HttpServletRequest req) {
        String prompt    = adapter.extractPrompt(body, FormatAdapter.Format.OPENAI);
        String model     = adapter.extractModel(body);
        String convId    = adapter.extractConversationId(body);
        String apiKey    = req.getHeader("Authorization");
        String sessionId = sessionIdExtractor.extract(req, convId, apiKey);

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
                 consumes = MediaType.APPLICATION_JSON_VALUE,
                 produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ObjectNode> anthropicMessages(@RequestBody JsonNode body,
                                                         HttpServletRequest req) {
        String prompt    = adapter.extractPrompt(body, FormatAdapter.Format.ANTHROPIC);
        String model     = adapter.extractModel(body);
        String apiKey    = req.getHeader("x-api-key");
        String sessionId = sessionIdExtractor.extract(req, null, apiKey);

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

    /**
     * Ollama model discovery endpoint. OpenWebUI and the ollama CLI call this to
     * populate their model dropdowns. Returns all registry keys in Ollama wire format.
     * Setting size=0 is safe — clients use it for display only; it does not affect routing.
     */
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
        // LangChain4j rejects null @MemoryId — use a per-request UUID for clients
        // (e.g. Continue.dev) that don't provide a stable session identifier.
        final String sid = (sessionId != null) ? sessionId : UUID.randomUUID().toString();

        // ── 0. FastAgent first — let @Tool routing decide ──────────────────────
        //
        // FastAgent (llama3.2:8b) is the only agent whose model supports the Ollama
        // tools API.  ClusterTools wires four @Tool methods into it: generateImage,
        // deepCodeReview, generateWithPlan, and reviewDirectory.  The LLM reads the
        // tool descriptions on every request and decides whether to call one.
        //
        // The architectural intent of @Tool is exactly this: a general agent sees its
        // tools and self-routes. Bypassing FastAgent means tools can never fire.
        //
        // Strategy:
        //   • If the client sent a specific model alias that maps to a specialist
        //     agent (plan, code, review, rag), honour it — the user explicitly chose
        //     that agent and its model is better suited for pure planning/coding/review.
        //   • In every other case (no model hint, unknown model, or model → "fast")
        //     send the request to FastAgent and let @Tool handle it.  This covers
        //     image generation, directory review, and general chat automatically —
        //     no keyword matching required.
        //
        // Why specialist agents still exist:
        //   Planner  (llama3:70b / 70B params) — far stronger at complex decomposition
        //   Coder    (qwen2.5-coder:32b)        — purpose-built for code generation
        //   Critics  (mistral:7b, deepseek:6.7b)— fast, focused reviewers
        //   Rag      (llama3.2:8b + Qdrant)     — document retrieval augmentation
        //
        // ── 1. Explicit model alias — honour the client's choice ───────────────
        if (registryEnabled && modelHint != null) {
            String category = modelAliasRegistry.get(modelHint.toLowerCase());
            if (category != null && !category.equals("fast")) {
                // Client explicitly chose a specialist; skip FastAgent.
                log.debug("Registry hit: '{}' → '{}' (session={})", modelHint, category, sid);
                return routeByCategory(category, sid, prompt);
            }
            if (category == null && registryLogMisses) {
                log.info("Registry miss for model '{}' — falling through to FastAgent", modelHint);
            }
        }

        // ── 2. FastAgent — @Tool decides whether to call a tool or just chat ───
        log.debug("Routing to FastAgent (tool-capable). session={}", sid);
        return fastAgent.chat(sid, prompt);
    }

    /**
     * Returns true when the prompt is clearly an image generation request.
    /**
     * Dispatches to a specialist agent when the client has explicitly named one
     * via a model alias.  Categories map directly to the best model for each task:
     *
     *   plan   → PlannerAgent  (llama3:70b — 70B params, strongest at decomposition)
     *   code   → CoderAgent    (qwen2.5-coder:32b — purpose-built for code generation)
     *   review → Critics       (mistral:7b + deepseek-coder:6.7b — fast, focused)
     *   rag    → RagAgent      (llama3.2:8b + Qdrant — document retrieval augmentation)
     *
     * "fast" and unknown categories are NOT handled here — they fall through to
     * FastAgent.chat() in dispatch() where @Tool can fire.
     */
    private String routeByCategory(String category, String sid, String prompt) {
        return switch (category) {
            case "code"   -> coderAgent.code(sid, prompt);
            case "plan"   -> plannerAgent.plan(sid, prompt);
            case "review" -> parallelCriticReview(sid, prompt);
            case "rag"    -> ragAgent.answer(sid, prompt);
            default       -> fastAgent.chat(sid, prompt);
        };
    }

    /**
     * Runs Critic1 and Critic2 in parallel and merges their feedback.
     * Total latency is bounded by the slower of the two critics, not their sum.
     */
    String parallelCriticReview(String sessionId, String code) {
        CompletableFuture<String> c1 = CompletableFuture.supplyAsync(
                () -> critic1Agent.review(sessionId, code));
        CompletableFuture<String> c2 = CompletableFuture.supplyAsync(
                () -> critic2Agent.review(sessionId, code));
        String review1 = c1.join();
        String review2 = c2.join();
        return """
                ## Critic 1 — Correctness & Bug Review

                %s

                ---

                ## Critic 2 — Design Quality & Security Review

                %s
                """.formatted(review1, review2);
    }
}
