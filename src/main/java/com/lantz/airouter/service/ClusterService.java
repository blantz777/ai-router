package com.lantz.airouter.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lantz.mcp.service.DispatchService;
import com.lantz.mcp.config.LocalConfig;
import com.lantz.airouter.agents.*;
import com.lantz.mcp.tools.McpToolProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Private-cluster implementation of {@link DispatchService}.
 *
 * All prompts route to FastAgent. Specialist agents (Planner, Coder, Critics, RAG)
 * are invoked directly via MCP tools ({@code generate_with_plan}, {@code deep_code_review},
 * {@code review_directory}) rather than through a model-alias registry.
 */
@Service
public class ClusterService extends DispatchService {

    private static final Logger log = LoggerFactory.getLogger(ClusterService.class);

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
        String sid = (sessionId != null) ? sessionId : UUID.randomUUID().toString();
        log.info("Routing: → FastAgent ({}) session={}", localConfig.getDefaultModelName(), sid);
        return fastAgent.chat(sid, prompt);
    }

    // ── Accessors ─────────────────────────────────────────────────────────────

    @Override
    public String findMcpTool(String prompt)    { return mcpTools.findMcpTool(prompt); }

    @Override
    public McpToolProvider getMcpTools()        { return mcpTools; }

    /**
     * Builds the tool input JSON for the given tool name by extracting the relevant
     * content from the natural-language prompt.  Used by both the Anthropic and
     * Ollama service paths.
     */
    @Override
    public ObjectNode buildToolArguments(ObjectMapper mapper, McpToolProvider provider,
                                         String toolName, String prompt) {
        ObjectNode args = mapper.createObjectNode();
        switch (toolName) {
            case "generate_image"     -> args.put("prompt",      prompt);
            case "deep_code_review"   -> args.put("code",        extractCodeBlock(prompt));
            case "review_directory"   -> args.put("path",        extractPath(prompt));
            case "generate_with_plan" -> args.put("description", prompt);
            default -> {
                String paramName = provider.toolDefinitions().stream()
                        .filter(t -> t.name().equalsIgnoreCase(toolName))
                        .findFirst()
                        .flatMap(td -> td.parameters().isEmpty()
                                ? java.util.Optional.empty()
                                : java.util.Optional.of(td.parameters().get(0).name()))
                        .orElse("input");
                args.put(paramName, extractParamValue(paramName, prompt));
            }
        }
        return args;
    }

    private String extractParamValue(String paramName, String prompt) {
        if ("location".equalsIgnoreCase(paramName)) return extractLocation(prompt);
        return prompt;
    }

    private String extractLocation(String prompt) {
        String clean = prompt.replaceAll("[?!.,]+$", "").strip();
        clean = clean.replaceAll("(?i)^Use [\\w_]+:\\s*", "");
        int nl = clean.indexOf('\n');
        if (nl >= 0) { String f = clean.substring(0, nl).strip(); if (!f.isEmpty()) clean = f; }
        Matcher m = Pattern.compile(
                        "(?i)\\b(?:in|for)\\s+([A-Z][\\w \\t,'-]+?)(?:\\s+(?:today|tonight|this\\s+\\w+|tomorrow|next\\s+\\w+))?$")
                .matcher(clean);
        if (m.find()) return m.group(1).replaceAll(",+$", "").strip();
        String stripped = clean
                .replaceAll("(?i)^(what(?:'s| is) the |how is the |is it going to |will it )", "")
                .replaceAll("(?i)^(weather|forecast|temperature|rain|snow|climate)\\s+(today\\s+|tonight\\s+)?", "")
                .replaceAll("(?i)^(in|for)\\s+", "")
                .strip();
        return stripped.isEmpty() ? prompt : stripped;
    }

    private String extractCodeBlock(String prompt) {
        Matcher m = Pattern.compile("```(?:\\w+)?\\n?(.*?)```", Pattern.DOTALL).matcher(prompt);
        return m.find() ? m.group(1).strip() : prompt;
    }

    private String extractPath(String prompt) {
        Matcher m = Pattern.compile("([/~][\\w./~-]{4,})").matcher(prompt);
        return m.find() ? m.group(1) : prompt;
    }

}
