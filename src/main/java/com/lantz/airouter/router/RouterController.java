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
 * Dispatch order on every request:
 *   1. Model alias registry lookup  — zero latency, no inference (if registry.enabled=true)
 *   2. Classifier-based routing     — one FastAgent inference call (~200-400ms)
 */
@RestController
public class RouterController {

    private static final Logger log = LoggerFactory.getLogger(RouterController.class);

    // ── Registry configuration ─────────────────────────────────────────────
    @Autowired
    private Map<String, String> modelAliasRegistry;

    @Value("${registry.enabled:true}")
    private boolean registryEnabled;

    @Value("${registry.fallback:classifier}")
    private String registryFallback;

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

        // ── 1. Registry lookup — zero latency, no classifier inference ─────────
        if (registryEnabled && modelHint != null) {
            String category = modelAliasRegistry.get(modelHint.toLowerCase());
            if (category != null) {
                log.debug("Registry hit: '{}' → '{}' (session={})", modelHint, category, sid);
                return routeByCategory(category, sid, prompt);
            }
            if (registryLogMisses) {
                log.info("Registry miss for model '{}' — falling back to {}",
                        modelHint, registryFallback);
            }
        }

        // ── 2. Classifier-based routing ────────────────────────────────────────
        String category;
        try {
            category = fastAgent.classify(prompt).trim().toLowerCase();
        } catch (Exception e) {
            log.warn("Classification failed, falling back to fast agent: {}", e.getMessage());
            category = "fast";
        }

        log.debug("Classifier routed to '{}' (session={})", category, sid);
        return routeByCategory(category, sid, prompt);
    }

    /**
     * Shared routing logic used by both the registry path and the classifier path.
     * Keeping this in one place means the two paths behave identically once a
     * category is known.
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
