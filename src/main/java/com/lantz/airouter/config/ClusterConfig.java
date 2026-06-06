package com.lantz.airouter.config;

import dev.langchain4j.model.ollama.OllamaChatModel;
import dev.langchain4j.rag.content.Content;
import dev.langchain4j.rag.content.retriever.ContentRetriever;
import dev.langchain4j.rag.content.retriever.EmbeddingStoreContentRetriever;
import dev.langchain4j.rag.query.Query;
import dev.langchain4j.store.embedding.qdrant.QdrantEmbeddingStore;
import dev.langchain4j.model.embedding.onnx.allminilml6v2.AllMiniLmL6V2EmbeddingModel;
import io.qdrant.client.QdrantClient;
import io.qdrant.client.QdrantGrpcClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import com.fasterxml.jackson.databind.JsonNode;
import com.lantz.mcpclient.ExternalMcpRegistry;
import com.lantz.protocol.interfaces.LocalConfig;
import com.lantz.mcpserver.pojo.ToolDefinition;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Spring configuration for the private AI cluster.
 *
 * <p>Provides all infrastructure beans required by the five LangChain4j agents:</p>
 * <ul>
 *   <li>{@code OllamaChatModel} beans — one per agent, each pointing to a distinct
 *       Ollama node on the LAN (Mac Pro, Mac Mini #1/#2/#3, M4 Mini)</li>
 *   <li>{@code ContentRetriever} beans — Qdrant-backed embedding retrievers with
 *       per-agent threshold and result-count tuning</li>
 *   <li>{@code QdrantClient} — single shared gRPC connection to the Qdrant server</li>
 *   <li>{@code Map<String,String> modelAliasRegistry} — maps incoming model-name strings
 *       to routing categories ({@code plan / code / review / rag / fast})</li>
 * </ul>
 *
 * <p>Also implements {@link LocalConfig} to supply the model catalogue, system message,
 * default model coordinates, and external MCP tool definitions to the protocol layer.</p>
 */
@Configuration
public class ClusterConfig implements LocalConfig {

    private static final Logger log = LoggerFactory.getLogger(ClusterConfig.class);

    @Value("${cluster.macpro.url}")
    private String macProUrl;
    @Value("${cluster.macpro.model}")
    private String macProModel;
    @Value("${cluster.macpro.timeout}")
    private String macProTimeout;

    @Value("${cluster.mini1.url}")
    private String mini1Url;
    @Value("${cluster.mini1.model}")
    private String mini1Model;
    @Value("${cluster.mini1.timeout}")
    private String mini1Timeout;

    @Value("${cluster.mini2.url}")
    private String mini2Url;
    @Value("${cluster.mini2.model}")
    private String mini2Model;
    @Value("${cluster.mini2.timeout}")
    private String mini2Timeout;

    @Value("${cluster.mini3.url}")
    private String mini3Url;
    @Value("${cluster.mini3.model}")
    private String mini3Model;
    @Value("${cluster.mini3.timeout}")
    private String mini3Timeout;

    // Fast / RAG agent — reads from the same properties the auto-configuration uses,
    // so the explicit fastModel bean and the auto-configured bean point to the same endpoint.
    @Value("${langchain4j.ollama.chat-model.base-url}")
    private String fastUrl;
    @Value("${langchain4j.ollama.chat-model.model-name}")
    private String fastModel;
    @Value("${langchain4j.ollama.chat-model.timeout}")
    private String fastTimeout;

    @Value("${mcp.server.name:private-cluster}")
    private String serverName;

    @Autowired
    private ExternalMcpRegistry externalMcpRegistry;

    @Value("${qdrant.host}")
    private String qdrantHost;
    @Value("${qdrant.port}")
    private int qdrantPort;
    @Value("${qdrant.api-key:}")
    private String qdrantApiKey;
    @Value("${qdrant.collection}")
    private String qdrantCollection;

    // Per-agent retriever tuning (retriever.* properties)
    @Value("${retriever.planner.max-results:5}")
    private int plannerMaxResults;
    @Value("${retriever.planner.min-score:0.72}")
    private double plannerMinScore;

    @Value("${retriever.coder.max-results:5}")
    private int coderMaxResults;
    @Value("${retriever.coder.min-score:0.75}")
    private double coderMinScore;

    @Value("${retriever.rag.max-results:8}")
    private int ragMaxResults;
    @Value("${retriever.rag.min-score:0.65}")
    private double ragMinScore;

    // ── LocalConfig ───────────────────────────────────────────────────────────

    /**
     * Cluster model catalogue for {@code GET /v1/models}.
     * Uses the injected model-name properties so the list stays in sync with
     * the actual agents rather than duplicating strings.
     */
    @Override
    public String[][] getModelsList() {
        return new String[][]{
            {macProModel,  "Mac Pro — Planner agent"},
            {mini3Model,   "2018 Mac Mini — Coder agent"},
            {mini1Model,   "Intel Mini #1 — Critic 1 agent"},
            {mini2Model,   "Intel Mini #2 — Critic 2 agent"},
            {fastModel,    "M4 Mini — RAG + Fast agent"},
            {serverName,   "Auto-routing across all agents"},
        };
    }

    /** Delegates to {@link ExternalMcpRegistry} for all discovered external tool definitions. */
    @Override
    public List<ToolDefinition> allToolDefinitions() {
        return externalMcpRegistry.allToolDefinitions();
    }

    /** Delegates to {@link ExternalMcpRegistry} for tool-specific prompt templates. */
    @Override
    public String buildPromptMessage(ToolDefinition tool, JsonNode args) {
        return externalMcpRegistry.buildPromptMessage(tool, args);
    }

    /** {@inheritDoc} Returns the base URL of the fast (M4 Mini) Ollama node. */
    @Override public String getDefaultModelUrl()     { return fastUrl; }

    /** {@inheritDoc} Returns the model name configured for the fast agent. */
    @Override public String getDefaultModelName()    { return fastModel; }

    /** {@inheritDoc} Returns the request timeout string (e.g. {@code "180s"}) for the fast model. */
    @Override public String getDefaultModelTimeout() { return fastTimeout; }

    /**
     * {@inheritDoc}
     *
     * <p>The system message is kept in sync with the {@code @SystemMessage} annotation on
     * {@link com.lantz.airouter.agents.FastAgent} so that both the LangChain4j agent path
     * and the direct Ollama streaming path ({@link com.lantz.protocol.utils.ProtocolUtils#ollamaStream})
     * use identical instructions.</p>
     */
    @Override
    public String getSystemMessage() {
        return """
                You are a helpful general-purpose assistant. Answer the user's question directly and thoroughly.

                Rules:
                - Respond with your actual answer only. Never include phrases like "Here's an example of \
                how you could respond", "Here's how I would answer", or any meta-commentary about your response.
                - Do not show example responses or hypothetical responses — just give your real answer.
                - Do not describe what you are about to do; just do it.
                - Do not mention that you are an AI or a language model unless directly asked.
                """;
    }

    /** Planner: llama3:70b on Mac Pro (10.0.1.250:11434) */
    @Bean
    public OllamaChatModel plannerModel() {
        return OllamaChatModel.builder()
                .baseUrl(macProUrl)
                .modelName(macProModel)
                .timeout(parseDuration(macProTimeout))
                .build();
    }

    /** Coder: qwen2.5-coder:32b on 2018 Mac Mini (10.0.1.248:11434) */
    @Bean
    public OllamaChatModel coderModel() {
        return OllamaChatModel.builder()
                .baseUrl(mini3Url)
                .modelName(mini3Model)
                .timeout(parseDuration(mini3Timeout))
                .logRequests(true)
                .build();
    }

    /** Critic 1: mistral:7b on Intel Mini #1 (10.0.1.252:11434) — correctness, bugs, edge cases */
    @Bean
    public OllamaChatModel critic1Model() {
        return OllamaChatModel.builder()
                .baseUrl(mini1Url)
                .modelName(mini1Model)
                .timeout(parseDuration(mini1Timeout))
                .logRequests(true)
                .build();
    }

    /** Critic 2: deepseek-coder:6.7b on Intel Mini #2 (10.0.1.253:11434) — quality, patterns, security */
    @Bean
    public OllamaChatModel critic2Model() {
        return OllamaChatModel.builder()
                .baseUrl(mini2Url)
                .modelName(mini2Model)
                .timeout(parseDuration(mini2Timeout))
                .logRequests(true)
                .build();
    }

    /**
     * Fast / RAG: qwen2.5:7b on M4 Mini native Ollama (:11434).
     * numCtx=8192 overrides Ollama's default of 4096, giving the model room for
     * the system prompt + RAG chunks + user turn + response without truncation.
     * qwen2.5:7b supports up to 32K; 8192 is a practical balance between context
     * headroom and memory/latency cost on the M4 Mini.
     */
    @Bean
    public OllamaChatModel fastModel() {
        return OllamaChatModel.builder()
                .baseUrl(fastUrl)
                .modelName(fastModel)
                .timeout(parseDuration(fastTimeout))
                .numCtx(8192)
                .numPredict(2048)
                .logRequests(true)
                .build();
    }

    /**
     * Model alias registry — maps incoming model name strings to routing categories.
     *
     * Covers two namespaces:
     *   Anthropic names  — what Claude Code sends in the model field (claude-sonnet-4-6, etc.)
     *   Ollama names     — what OpenWebUI / Continue.dev / ollama CLI send
     *   Shortcut aliases — convenience names for direct routing without a full model name
     *
     * All lookups are lowercased before matching (see RouterController.dispatch).
     * Map.ofEntries() is required because Map.of() caps at 10 entries.
     *
     * Implementation note: maps to category strings ("plan", "code", "review", "rag", "fast")
     * rather than raw ChatLanguageModel beans. This means dispatch still flows through the
     * {@code @AiService} agents, preserving system prompts and session memory for all paths.
     */
    @Bean
    public Map<String, String> modelAliasRegistry() {
        return Map.ofEntries(
                // ── Anthropic model names (sent by Claude Code) ───────────────────────
                Map.entry("claude-opus-4-5",    "plan"),
                Map.entry("claude-opus-4-6",    "plan"),
                Map.entry("claude-sonnet-4-5",  "code"),
                Map.entry("claude-sonnet-4-6",  "code"),
                Map.entry("claude-haiku-4-5",   "fast"),
                // ── Ollama model names ────────────────────────────────────────────────
                Map.entry("llama3:70b",              "plan"),
                Map.entry("llama3:70b-q4_k_m",       "plan"),
                Map.entry("qwen2.5-coder:32b",       "code"),
                Map.entry("qwen2.5-coder:32b-q4",    "code"),
                Map.entry("mistral:7b",              "review"),
                Map.entry("deepseek-coder:6.7b",     "review"),
                Map.entry("llama3.2:8b",             "fast"),
                Map.entry("llama3.1:8b",             "fast"),
                Map.entry("qwen2.5:7b",              "fast"),
                // ── Shortcut aliases ──────────────────────────────────────────────────
                Map.entry("planner",   "plan"),
                Map.entry("coder",     "code"),
                Map.entry("critic",    "review"),
                Map.entry("review",    "review"),
                Map.entry("rag",       "rag"),
                Map.entry("documents", "rag"),
                Map.entry("fast",      "fast"),
                Map.entry("image",     "fast"),
                // "auto" is the recommended OpenWebUI default: routes to FastAgent so
                // @Tool fires for image generation, directory review, etc. Use the
                // explicit model names above when you specifically want a specialist.
                Map.entry("auto",      "fast")
        );
    }

    /**
     * Single shared Qdrant gRPC client.  One connection shared across all three
     * retriever beans — avoids opening multiple gRPC channels to the same host.
     *
     * checkCompatibility=false: suppresses the startup WARN that QdrantGrpcClient
     * logs when it cannot reach the server during Spring context initialisation
     * (e.g. CI, cold boot, or Qdrant not yet running).
     */
    @Bean
    public QdrantClient qdrantClient() {
        QdrantGrpcClient.Builder builder = QdrantGrpcClient
                .newBuilder(qdrantHost, qdrantPort, false, false);
        if (qdrantApiKey != null && !qdrantApiKey.isBlank()) {
            builder.withApiKey(qdrantApiKey);
        }
        return new QdrantClient(builder.build());
    }

    /**
     * Planner retriever — minScore=0.72, maxResults=5.
     * Moderate threshold: planning benefits from broader project context,
     * but irrelevant chunks can derail the decomposition step.
     */
    @Bean
    public ContentRetriever plannerRetriever(QdrantClient qdrantClient) {
        return buildRetriever(qdrantClient, plannerMaxResults, plannerMinScore);
    }

    /**
     * Coder retriever — minScore=0.75, maxResults=5.
     * Highest threshold: code snippets injected as context must be precise.
     * A near-miss chunk with subtly different semantics produces wrong code.
     */
    @Bean
    public ContentRetriever coderRetriever(QdrantClient qdrantClient) {
        return buildRetriever(qdrantClient, coderMaxResults, coderMinScore);
    }

    /**
     * RAG retriever — minScore=0.65, maxResults=8.
     * Lowest threshold + most results: the dedicated Q&amp;A agent wants broad
     * coverage so it can synthesise an answer from multiple document chunks.
     */
    @Bean
    public ContentRetriever ragRetriever(QdrantClient qdrantClient) {
        return buildRetriever(qdrantClient, ragMaxResults, ragMinScore);
    }

    /**
     * Shared factory — builds an EmbeddingStoreContentRetriever wrapped in a
     * FallbackContentRetriever.  The wrapper catches any runtime exception from
     * Qdrant (NOT_FOUND, UNAUTHENTICATED, network error, etc.) and returns an
     * empty result list rather than propagating the error to the agent.  This
     * means the agent answers from its training knowledge when Qdrant is
     * unavailable, instead of throwing an exception mid-inference.
     */
    private ContentRetriever buildRetriever(QdrantClient qdrantClient,
                                             int maxResults, double minScore) {
        QdrantEmbeddingStore store = QdrantEmbeddingStore.builder()
                .client(qdrantClient)
                .collectionName(qdrantCollection)
                .build();

        ContentRetriever delegate = EmbeddingStoreContentRetriever.builder()
                .embeddingStore(store)
                .embeddingModel(new AllMiniLmL6V2EmbeddingModel())
                .maxResults(maxResults)
                .minScore(minScore)
                .build();

        return new FallbackContentRetriever(delegate, qdrantCollection);
    }

    /**
     * Wraps a ContentRetriever so that any exception during retrieval is caught,
     * logged at WARN level, and treated as "no relevant documents found".
     * The agent call continues normally — it just has no injected context.
     *
     * Handles: Qdrant NOT_FOUND (collection missing), UNAUTHENTICATED (bad key),
     * network timeouts, and any other gRPC StatusRuntimeException.
     */
    private static class FallbackContentRetriever implements ContentRetriever {
        private final ContentRetriever delegate;
        private final String collectionName;

        FallbackContentRetriever(ContentRetriever delegate, String collectionName) {
            this.delegate = delegate;
            this.collectionName = collectionName;
        }

        @Override
        public List<Content> retrieve(Query query) {
            try {
                return delegate.retrieve(query);
            } catch (Exception e) {
                log.warn("Qdrant retrieval failed for collection '{}' — proceeding without context: {}",
                        collectionName, e.getMessage());
                return Collections.emptyList();
            }
        }
    }

    /**
     * Parses a duration string in the form {@code "Ns"} (e.g. {@code "60s"}, {@code "180s"})
     * into a {@link Duration}. Falls back to 60 seconds if the format is not recognised.
     *
     * @param value a duration property value ending with {@code "s"}
     * @return the parsed {@link Duration}
     */
    private Duration parseDuration(String value) {
        // Handles "60s", "120s", "180s" format from properties
        if (value.endsWith("s")) {
            return Duration.ofSeconds(Long.parseLong(value.substring(0, value.length() - 1)));
        }
        return Duration.ofSeconds(60);
    }
}
