package com.lantz.airouter.service;

import com.lantz.airouter.agents.*;
import com.lantz.airouter.config.LocalConfig;
import com.lantz.mcp.McpToolProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * Private-cluster implementation of {@link DispatchService}.
 *
 * Routes prompts to the appropriate LangChain4j agent via the model-alias
 * registry, and exposes specialist routing, parallel critic review, and
 * MCP tool accessors to the protocol services.
 */
@Service
public class ClusterService implements DispatchService {

    private static final Logger log = LoggerFactory.getLogger(ClusterService.class);

    // ── Registry ──────────────────────────────────────────────────────────────
    @Autowired
    private Map<String, String> modelAliasRegistry;

    @Value("${registry.enabled:true}")
    private boolean registryEnabled;

    @Value("${registry.log-misses:true}")
    private boolean registryLogMisses;

    // ── Agents ────────────────────────────────────────────────────────────────
    private final PlannerAgent    plannerAgent;
    private final CoderAgent      coderAgent;
    private final Critic1Agent    critic1Agent;
    private final Critic2Agent    critic2Agent;
    private final RagAgent        ragAgent;
    private final FastAgent       fastAgent;
    private final McpToolProvider mcpTools;
    private final LocalConfig     localConfig;

    public ClusterService(PlannerAgent plannerAgent, CoderAgent coderAgent,
                          Critic1Agent critic1Agent, Critic2Agent critic2Agent,
                          RagAgent ragAgent, FastAgent fastAgent,
                          McpToolProvider mcpTools, LocalConfig localConfig) {
        this.plannerAgent = plannerAgent;
        this.coderAgent   = coderAgent;
        this.critic1Agent = critic1Agent;
        this.critic2Agent = critic2Agent;
        this.ragAgent     = ragAgent;
        this.fastAgent    = fastAgent;
        this.mcpTools     = mcpTools;
        this.localConfig  = localConfig;
    }

    // ── DispatchService ───────────────────────────────────────────────────────

    @Override
    public String dispatch(String prompt, String modelHint, String sessionId) {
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

        log.info("Routing: → FastAgent ({}) session={}", localConfig.getDefaultModelName(), sid);
        return fastAgent.chat(sid, prompt);
    }

    // ── Cluster-specific routing ──────────────────────────────────────────────

    /**
     * Returns the specialist category for a model hint if the registry maps it to
     * plan/code/review/rag, or {@code null} if the request should go to FastAgent.
     */
    public String resolveSpecialistCategory(String modelHint) {
        if (!registryEnabled || modelHint == null) return null;
        String category = modelAliasRegistry.get(modelHint.toLowerCase());
        return (category != null && !category.equals("fast")) ? category : null;
    }

    public String routeByCategory(String category, String sid, String prompt) {
        log.info("Dispatch: category='{}' → {} session={}", category, agentLabel(category), sid);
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
            case "review" -> "Critic1+2 (mistral:7b @ .252 | deepseek-coder:6.7b @ .253)";
            case "rag"    -> "RagAgent (qwen2.5:7b + Qdrant @ 10.0.0.254:6334)";
            default       -> "FastAgent (qwen2.5:7b @ 10.0.1.251:11434)";
        };
    }

    public String parallelCriticReview(String sessionId, String code) {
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

    // ── Accessors ─────────────────────────────────────────────────────────────

    public Map<String, String> getModelAliasRegistry() { return modelAliasRegistry; }

    public String findMcpTool(String prompt)    { return mcpTools.findMcpTool(prompt); }
    public String getMcpServerName()            { return mcpTools.mcpServerName(); }
    public McpToolProvider getMcpTools()        { return mcpTools; }
}
