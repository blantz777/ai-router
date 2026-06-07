package com.lantz.airouter.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lantz.airouter.agents.*;
import com.lantz.mcpserver.config.McpToolProvider;
import com.lantz.protocol.interfaces.DispatchService;
import com.lantz.protocol.interfaces.LocalConfig;
import com.lantz.protocol.utils.ProtocolUtils;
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
    private final ProtocolUtils   protocolUtils;
    private final ObjectMapper    objectMapper;

    public ClusterService(PlannerAgent plannerAgent, CoderAgent coderAgent,
                          Critic1Agent critic1Agent, Critic2Agent critic2Agent,
                          RagAgent ragAgent, FastAgent fastAgent,
                          McpToolProvider mcpTools, LocalConfig localConfig,
                          ProtocolUtils protocolUtils, ObjectMapper objectMapper) {
        this.plannerAgent  = plannerAgent;
        this.coderAgent    = coderAgent;
        this.critic1Agent  = critic1Agent;
        this.critic2Agent  = critic2Agent;
        this.ragAgent      = ragAgent;
        this.fastAgent     = fastAgent;
        this.mcpTools      = mcpTools;
        this.localConfig   = localConfig;
        this.protocolUtils = protocolUtils;
        this.objectMapper  = objectMapper;
    }

    // ── DispatchService ───────────────────────────────────────────────────────

    /**
     * Routes a prompt to the appropriate agent based on the model hint.
     *
     * <p>If the registry maps {@code modelHint} to a specialist category ({@code plan},
     * {@code code}, or {@code review}), the request goes directly to that agent.
     * All other requests — including registry misses and the {@code "fast"} category —
     * fall through to {@link FastAgent}.</p>
     *
     * @param prompt    the user prompt
     * @param modelHint optional model name or alias from the request (may be {@code null})
     * @param sessionId optional session ID for memory continuity; a random UUID is used
     *                  if {@code null}
     * @return the agent's text response
     */
    @Override
    public String dispatch(String prompt, String modelHint, String sessionId) {
        final String sid = (sessionId != null) ? sessionId : UUID.randomUUID().toString();

        // ── MCP tool detection ────────────────────────────────────────────────
        // Checked before model routing so all protocols (Anthropic narration path,
        // Ollama, Gemini, OpenAI) get tool handling for free via a single call site.
        // Skipped for internal/scorer sessions (e.g. Gemini CLI complexity scorer)
        // whose prompts contain rubric text and file paths that trigger false positives.
        String toolName = sid.endsWith(":scorer") ? null : mcpTools.findMcpTool(prompt);
        if (toolName != null) {
            log.info("Dispatch: MCP tool='{}' session={}", toolName, sid);
            try {
                ObjectNode args     = protocolUtils.buildToolArguments(objectMapper, mcpTools, toolName, prompt);
                var        result   = mcpTools.dispatchToolCall(toolName, args, sid);
                String     toolText = protocolUtils.extractTextFromToolResult(result);
                if (toolText.contains("Image generated successfully")) {
                    // Return URL directly — FastAgent cannot see the image and would hallucinate a description.
                    String url = "";
                    for (String line : toolText.split("\n"))
                        if (line.startsWith("URL:")) { url = line.substring(4).strip(); break; }
                    return url.isBlank() ? toolText : "Image generated successfully.\nView it at: " + url;
                }
                String narration = "The following information was retrieved:\n\n"
                        + toolText
                        + "\n\nPlease provide a concise, conversational response based on this data.";
                return fastAgent.chat(sid, narration);
            } catch (Exception e) {
                log.error("Dispatch: MCP tool='{}' failed: {}", toolName, e.getMessage(), e);
                // fall through to normal agent routing
            }
        }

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

    /**
     * Dispatches a prompt to the agent that corresponds to the given routing category.
     *
     * <p>Valid categories: {@code "plan"} → {@link PlannerAgent},
     * {@code "code"} → {@link CoderAgent},
     * {@code "review"} → parallel {@link Critic1Agent} + {@link Critic2Agent},
     * {@code "rag"} → {@link RagAgent},
     * any other value → {@link FastAgent}.</p>
     *
     * @param category routing category string
     * @param sid      session ID for agent memory continuity
     * @param prompt   user prompt
     * @return the agent's text response
     */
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

    /**
     * Runs {@link Critic1Agent} (correctness) and {@link Critic2Agent} (design/security)
     * concurrently and merges their reports into a single Markdown string.
     *
     * <p>Total latency is bounded by the slower of the two critics, not their sum.</p>
     *
     * @param sessionId session ID shared by both critic calls for memory continuity
     * @param code      source code (or original + improved version) to review
     * @return a Markdown report with two sections: Critic 1 and Critic 2
     */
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

    /** Returns the full model-alias registry (model name → routing category). */
    public Map<String, String> getModelAliasRegistry() { return modelAliasRegistry; }

    /**
     * Scans the MCP tool catalogue for a tool whose detection predicate matches
     * {@code prompt} and returns the tool name, or {@code null} if no tool matches.
     *
     * @param prompt the incoming user prompt to check
     * @return a matching MCP tool name, or {@code null}
     */
    public String findMcpTool(String prompt)    { return mcpTools.findMcpTool(prompt); }

    /** Returns the MCP server name advertised during the {@code initialize} handshake. */
    public String getMcpServerName()            { return mcpTools.mcpServerName(); }

    /** Returns the {@link McpToolProvider} that manages the cluster's MCP tool catalogue. */
    public McpToolProvider getMcpTools()        { return mcpTools; }
}
