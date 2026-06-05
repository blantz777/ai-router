package com.lantz.airouter.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lantz.airouter.agents.*;
import com.lantz.mcp.McpToolProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Shared routing and streaming logic used by all protocol controllers.
 *
 * Responsibilities
 * ────────────────
 *   dispatch()               — registry + FastAgent routing
 *   resolveSpecialistCategory() — registry-only lookup (null → FastAgent)
 *   routeByCategory()        — delegate to the right agent
 *   parallelCriticReview()   — run Critic1 + Critic2 concurrently
 *   ollamaStream()           — proxy Ollama /api/chat as a token stream
 *   stripSystemReminders()   — clean Claude Code meta-injection from prompts
 *   extractToolResultText()  — detect tool_result follow-ups from Claude Code
 */
@Service
public class DispatchService {

    private static final Logger log = LoggerFactory.getLogger(DispatchService.class);

    /**
     * System message for the direct Ollama streaming path (bypasses FastAgent).
     * Keep in sync with FastAgent.java's @SystemMessage.
     */
    static final String FAST_SYSTEM_MESSAGE = """
            You are a helpful general-purpose assistant. Answer the user's question directly and thoroughly.

            Rules:
            - Respond with your actual answer only. Never include phrases like "Here's an example of \
            how you could respond", "Here's how I would answer", or any meta-commentary about your response.
            - Do not show example responses or hypothetical responses — just give your real answer.
            - Do not describe what you are about to do; just do it.
            - Do not mention that you are an AI or a language model unless directly asked.
            """;

    // ── Fast model ────────────────────────────────────────────────────────────
    @Value("${langchain4j.ollama.chat-model.base-url}")
    private String fastModelUrl;

    @Value("${langchain4j.ollama.chat-model.model-name}")
    private String fastModelName;

    @Value("${langchain4j.ollama.chat-model.timeout:180s}")
    private String fastModelTimeout;

    // ── Registry ──────────────────────────────────────────────────────────────
    @Autowired
    private Map<String, String> modelAliasRegistry;

    @Value("${registry.enabled:true}")
    private boolean registryEnabled;

    @Value("${registry.log-misses:true}")
    private boolean registryLogMisses;

    // ── Agents ────────────────────────────────────────────────────────────────
    private final PlannerAgent  plannerAgent;
    private final CoderAgent    coderAgent;
    private final Critic1Agent  critic1Agent;
    private final Critic2Agent  critic2Agent;
    private final RagAgent      ragAgent;
    private final FastAgent     fastAgent;
    public final McpToolProvider mcpTools;

    private final ObjectMapper mapper = new ObjectMapper();

    public DispatchService(PlannerAgent plannerAgent, CoderAgent coderAgent,
                           Critic1Agent critic1Agent, Critic2Agent critic2Agent,
                           RagAgent ragAgent, FastAgent fastAgent,
                           McpToolProvider mcpTools) {
        this.plannerAgent = plannerAgent;
        this.coderAgent   = coderAgent;
        this.critic1Agent = critic1Agent;
        this.critic2Agent = critic2Agent;
        this.ragAgent     = ragAgent;
        this.fastAgent    = fastAgent;
        this.mcpTools     = mcpTools;
    }

    // ── Routing ───────────────────────────────────────────────────────────────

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

        log.info("Routing: → FastAgent ({} @ {}) session={}", fastModelName, fastModelUrl, sid);
        return fastAgent.chat(sid, prompt);
    }

    /**
     * Returns the specialist category for a model hint if the registry maps it to
     * plan/code/review/rag, or null if the request should go to FastAgent.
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

    // ── Ollama streaming ──────────────────────────────────────────────────────

    /**
     * Functional interface for Ollama chunk callbacks.
     * Declared here so controllers can pass typed lambdas without extra imports.
     */
    @FunctionalInterface
    public interface ChunkHandler {
        void handle(String text, boolean done) throws IOException;
    }

    /**
     * Opens a streaming /api/chat call to Ollama, invokes handler for each token,
     * and returns the total token count.
     */
    public int ollamaStream(String prompt, ChunkHandler handler) throws Exception {
        ObjectNode sysMsg  = mapper.createObjectNode().put("role","system").put("content", FAST_SYSTEM_MESSAGE);
        ObjectNode userMsg = mapper.createObjectNode().put("role","user").put("content", prompt);
        ArrayNode messages = mapper.createArrayNode().add(sysMsg).add(userMsg);

        ObjectNode body = mapper.createObjectNode();
        body.put("model", fastModelName);
        body.set("messages", messages);
        body.put("stream", true);
        body.putObject("options").put("num_ctx", 8192).put("num_predict", 2048);

        long timeoutSecs = parseTimeoutSecs(fastModelTimeout, 180);
        log.info("OllamaStream → {} model={} promptLen={}",
                fastModelUrl, fastModelName, prompt.length());
        log.debug("OllamaStream prompt:\n{}", prompt);
        long start = System.currentTimeMillis();

        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10)).build();
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(fastModelUrl + "/api/chat"))
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(timeoutSecs))
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)))
                .build();

        HttpResponse<InputStream> response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
        if (response.statusCode() != 200)
            throw new IllegalStateException("Ollama returned HTTP " + response.statusCode());

        int tokenCount = 0;
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) continue;
                try {
                    JsonNode chunk = mapper.readTree(line);
                    boolean done  = chunk.path("done").asBoolean(false);
                    String  text  = chunk.path("message").path("content").asText("");
                    if (!done && !text.isEmpty()) tokenCount++;
                    handler.handle(text, done);
                } catch (Exception e) {
                    log.warn("OllamaStream: failed to parse chunk: {}", e.getMessage());
                }
            }
        }
        log.info("OllamaStream ← {} tokens in {}ms", tokenCount, System.currentTimeMillis() - start);
        return tokenCount;
    }

    // ── Accessors used by controllers ─────────────────────────────────────────

    public String getFastModelName() { return fastModelName; }

    /** SseEmitter timeout derived from the fast-model timeout property. */
    public long getSseTimeoutMs() {
        return parseTimeoutSecs(fastModelTimeout, 180) * 1000L;
    }

    public Map<String, String> getModelAliasRegistry() { return modelAliasRegistry; }

    // ── Static prompt utilities ───────────────────────────────────────────────

    /**
     * Strips all Claude Code meta-injection blocks from a prompt, leaving only
     * the actual user text.
     *
     * <p>Tag patterns and their handling:</p>
     * <ul>
     *   <li>{@code <system-reminder>…</system-reminder>} — removed entirely (CLAUDE.md, skills, date)</li>
     *   <li>{@code <command-name>…</command-name>} — removed entirely (tool identifier, not user text)</li>
     *   <li>{@code <command-message>…</command-message>} — removed entirely (tool description)</li>
     *   <li>{@code <command-args>…</command-args>} — <strong>tags stripped, content kept</strong>:
     *       the content IS the user's input to the slash command and must not be discarded</li>
     *   <li>{@code <local-command-stdout>…</local-command-stdout>} — removed entirely</li>
     *   <li>{@code <local-command-stderr>…</local-command-stderr>} — removed entirely</li>
     *   <li>{@code <session>…</session>} — tags stripped, content kept (same as command-args)</li>
     * </ul>
     *
     * <p>If any of these tags are left in the prompt they reach tool argument
     * builders (e.g. weather location extraction) and produce malformed requests
     * to downstream services.</p>
     */
    public static String stripSystemReminders(String prompt) {
        if (prompt == null) return "";

        // Remove blocks whose entire content is meta (not user text)
        String cleaned = prompt
                .replaceAll("(?s)<system-reminder>.*?</system-reminder>", "")
                .replaceAll("(?s)<command-name>.*?</command-name>", "")
                .replaceAll("(?s)<command-message>.*?</command-message>", "")
                .replaceAll("(?s)<local-command-stdout>.*?</local-command-stdout>", "")
                .replaceAll("(?s)<local-command-stderr>.*?</local-command-stderr>", "");

        // <command-args> and <session> wrap real user text — strip the tags, keep the content
        Matcher cmdArgs = Pattern.compile("(?s)<command-args>(.*?)</command-args>").matcher(cleaned);
        if (cmdArgs.find()) cleaned = cmdArgs.replaceAll("$1");

        Matcher session = Pattern.compile("(?s)<session>(.*?)</session>").matcher(cleaned);
        if (session.find()) cleaned = session.group(1);

        return cleaned.replaceAll("[ \\t]+", " ").strip();
    }

    /**
     * Extracts the content of the {@code <command-message>} tag, if present.
     *
     * <p>When Claude Code fires an MCP prompt slash command (e.g.
     * {@code /mcp__private-cluster__get_weather_forecast Tampa, FL}), it injects
     * the text returned by {@link com.lantz.mcp.McpToolProvider#buildPromptMessage}
     * into the message as {@code <command-message>Weather forecast for Tampa, FL</command-message>}.
     * {@link #stripSystemReminders} discards this tag's content along with the others;
     * this method extracts it <em>before</em> stripping so the caller can use it as
     * the effective prompt — preserving the keyword-rich text that triggers tool
     * detection even when the raw {@code <command-args>} value is bare (e.g. just
     * {@code "Tampa, FL"} with no weather-related keywords).</p>
     *
     * @param rawPrompt the unstripped prompt text
     * @return the {@code <command-message>} content, or {@code null} if absent or blank
     */
    public static String extractSlashCommandMessage(String rawPrompt) {
        if (rawPrompt == null || rawPrompt.isBlank()) return null;
        Matcher m = Pattern.compile("(?s)<command-message>(.*?)</command-message>")
                           .matcher(rawPrompt);
        if (!m.find()) return null;
        String content = m.group(1).strip();
        return content.isEmpty() ? null : content;
    }

    /**
     * Extracts the content of the {@code <command-args>} tag, if present.
     *
     * <p>For MCP prompt slash commands the raw user argument (e.g. {@code "Tampa, FL"}
     * or {@code "the weather tomorrow in Tampa, FL"}) lives in {@code <command-args>}.
     * Using this directly for argument extraction avoids the problem of the
     * {@link com.lantz.mcp.McpToolProvider#buildPromptMessage} text appearing as plain
     * text alongside {@code <command-args>} in the prompt, which confuses location
     * parsing when the lazy regex spans the newline between them.</p>
     *
     * @param rawPrompt the unstripped prompt text
     * @return the {@code <command-args>} content, or {@code null} if absent or blank
     */
    public static String extractSlashCommandArgs(String rawPrompt) {
        if (rawPrompt == null || rawPrompt.isBlank()) return null;
        Matcher m = Pattern.compile("(?s)<command-args>(.*?)</command-args>")
                           .matcher(rawPrompt);
        if (!m.find()) return null;
        String content = m.group(1).strip();
        return content.isEmpty() ? null : content;
    }

    /**
     * Extracts the bare MCP tool name from a {@code <command-name>} tag, if present.
     *
     * <p>When Claude Code fires a slash command such as
     * {@code /mcp__private-cluster__generate_image}, it injects the full qualified
     * name into the message as
     * {@code <command-name>mcp__server__toolName</command-name>}.  This method
     * extracts the bare tool name (e.g. {@code generate_image}) so the router can
     * skip keyword detection and directly invoke the right tool.</p>
     *
     * @param rawPrompt the unstripped prompt text (before {@link #stripSystemReminders})
     * @return the bare tool name (e.g. {@code "generate_image"}), or {@code null} if
     *         the message is not an MCP slash command invocation
     */
    public static String extractSlashCommandTool(String rawPrompt) {
        if (rawPrompt == null || rawPrompt.isBlank()) return null;
        // Claude Code may place the qualified MCP tool name in either <command-name>
        // or <command-message>, with or without a leading "/".
        // Pattern:  mcp__serverName__toolName
        //   [^_<]+  — server name (hyphens OK, stops at underscore)
        //   [^<\s]+ — tool name (underscores OK, stops at < or whitespace)
        Matcher m = Pattern.compile(
                "(?i)<command-(?:name|message)>\\s*/?mcp__[^_<]+__([^<\\s]+)")
                .matcher(rawPrompt);
        if (m.find()) return m.group(1).strip();

        // For multi-word arguments Claude Code may fail to invoke the MCP prompt
        // and inject <local-command-stdout>Unknown command: /mcp__server__tool</local-command-stdout>.
        // Extract the tool name from that failure output so the router can still route the call.
        Matcher failed = Pattern.compile(
                "(?i)<local-command-stdout>\\s*Unknown command:\\s*/?mcp__[^_<\\s]+__([^<\\s]+)")
                .matcher(rawPrompt);
        return failed.find() ? failed.group(1).strip() : null;
    }

    /**
     * Extracts the argument portion of an inline slash command invocation.
     *
     * <p>When the user types {@code /mcp__server__tool some arguments here} and Claude Code
     * fails to parse the multi-word argument through the normal prompt mechanism, the raw
     * message text still contains the full command line.  This method finds that line and
     * returns everything after the tool name as the argument string.</p>
     *
     * <p>Example: {@code "/mcp__private-cluster__get_weather_forecast the weather tomorrow in Tampa, FL"}
     * → {@code "the weather tomorrow in Tampa, FL"}</p>
     *
     * @param rawPrompt the unstripped prompt text
     * @return the inline argument, or {@code null} if no slash-command line is found
     */
    public static String extractInlineSlashCommandArgs(String rawPrompt) {
        if (rawPrompt == null || rawPrompt.isBlank()) return null;
        Matcher m = Pattern.compile("(?m)^/?mcp__[^_\\s]+__\\S+\\s+(.+)$")
                           .matcher(rawPrompt);
        if (!m.find()) return null;
        String args = m.group(1).strip();
        return args.isEmpty() ? null : args;
    }

    /**
     * If the last user message in the body is a tool_result (Claude Code returning
     * the MCP tool's output), extracts and returns the text content. Returns null
     * for a normal user prompt.
     */
    public static String extractToolResultText(JsonNode body) {
        JsonNode messages = body.path("messages");
        if (!messages.isArray() || messages.isEmpty()) return null;
        JsonNode lastMsg = messages.get(messages.size() - 1);
        if (!"user".equals(lastMsg.path("role").asText())) return null;
        JsonNode content = lastMsg.path("content");
        if (!content.isArray()) return null;
        for (JsonNode block : content) {
            if ("tool_result".equals(block.path("type").asText())) {
                JsonNode tc = block.path("content");
                if (tc.isTextual()) return tc.asText();
                if (tc.isArray()) {
                    StringBuilder sb = new StringBuilder();
                    for (JsonNode item : tc)
                        if ("text".equals(item.path("type").asText())) sb.append(item.path("text").asText());
                    return sb.toString();
                }
            }
        }
        return null;
    }

    public static long parseTimeoutSecs(String value, long fallback) {
        if (value != null && value.endsWith("s")) {
            try { return Long.parseLong(value.substring(0, value.length() - 1)); }
            catch (NumberFormatException ignored) {}
        }
        return fallback;
    }
}
