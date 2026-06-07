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
import com.lantz.airouter.registry.BackendProperties;
import com.lantz.airouter.registry.BackendRegistry;
import com.lantz.airouter.registry.BackendsConfiguration;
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

/**
 * Spring configuration for the private AI cluster.
 *
 * <p>Provides all infrastructure beans required by the five LangChain4j agents.
 * All backend coordinates (URL, model name, timeout) are read from the
 * {@code backends[*].*} property block via {@link BackendsConfiguration} —
 * no per-node {@code @Value} fields remain.</p>
 *
 * <ul>
 *   <li>{@code OllamaChatModel} beans — one per agent, each derived from the
 *       matching backend entry in {@link BackendsConfiguration}.</li>
 *   <li>{@code ContentRetriever} beans — Qdrant-backed embedding retrievers.</li>
 *   <li>{@code QdrantClient} — single shared gRPC connection.</li>
 * </ul>
 *
 * <p>Also implements {@link LocalConfig} to supply the model catalogue, system
 * message, and default model coordinates to the protocol layer.
 * {@link #getModelsList()} delegates to {@link BackendRegistry#allModels()} so
 * the catalogue reflects the live set of discovered models.</p>
 */
@Configuration
public class ClusterConfig implements LocalConfig {

    /** Creates a {@code ClusterConfig}; all fields are injected by Spring. */
    public ClusterConfig() {}

    private static final Logger log = LoggerFactory.getLogger(ClusterConfig.class);

    @Autowired private BackendsConfiguration backendsConfig;
    @Autowired private BackendRegistry       backendRegistry;
    @Autowired private ExternalMcpRegistry   externalMcpRegistry;

    @Value("${mcp.server.name:private-cluster}")
    private String serverName;

    @Value("${qdrant.host}")
    private String qdrantHost;
    @Value("${qdrant.port}")
    private int qdrantPort;
    @Value("${qdrant.api-key:}")
    private String qdrantApiKey;
    @Value("${qdrant.collection}")
    private String qdrantCollection;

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
     * Returns the live model catalogue from the {@link BackendRegistry}.
     * The list grows automatically as models are added to any backend node.
     *
     * <p>Short role aliases (planner, coder, etc.) are appended so clients
     * always see them regardless of what Ollama reports.</p>
     */
    @Override
    public String[][] getModelsList() {
        // Live models from registry
        List<String[]> models = new java.util.ArrayList<>(backendRegistry.allModels());

        // Static role shortcuts — always advertise these (must mirror SHORT_ALIASES in ClusterService)
        models.add(new String[]{"planner",   "Shortcut → Planner agent (plan role)"});
        models.add(new String[]{"coder",     "Shortcut → Coder agent (code role)"});
        models.add(new String[]{"critic",    "Shortcut → parallel Critic (review role)"});
        models.add(new String[]{"review",    "Shortcut → parallel Critic (review role)"});
        models.add(new String[]{"rag",       "Shortcut → RAG agent (rag role)"});
        models.add(new String[]{"documents", "Shortcut → RAG agent (rag role)"});
        models.add(new String[]{"fast",      "Shortcut → FastAgent"});
        models.add(new String[]{"auto",      "Default — routes to FastAgent"});

        return models.toArray(new String[0][]);
    }

    /** {@inheritDoc} */
    @Override
    public List<ToolDefinition> allToolDefinitions() {
        return externalMcpRegistry.allToolDefinitions();
    }

    /** {@inheritDoc} */
    @Override
    public String buildPromptMessage(ToolDefinition tool, JsonNode args) {
        return externalMcpRegistry.buildPromptMessage(tool, args);
    }

    /** Returns the base URL of the fast (M4 Mini) backend. */
    @Override
    public String getDefaultModelUrl() {
        return fastBackend().getUrl();
    }

    /** Returns the model name configured for the fast agent. */
    @Override
    public String getDefaultModelName() {
        return fastBackend().getDefaultModel();
    }

    /** Returns the request timeout string for the fast model (e.g. {@code "180s"}). */
    @Override
    public String getDefaultModelTimeout() {
        return fastBackend().getTimeout();
    }

    /**
     * System prompt for FastAgent and the direct Ollama streaming path.
     * Keep in sync with the {@code @SystemMessage} on {@link com.lantz.airouter.agents.FastAgent}.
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

    // ── Request logging ───────────────────────────────────────────────────────

    @Value("${logging.requests.enabled:true}")
    private boolean logRequestsEnabled;

    /**
     * Logs every inbound HTTP request at INFO level: method, URI, first 4 KB of body.
     * Set {@code logging.requests.enabled=false} in application.properties to silence.
     *
     * @return the configured {@link RequestLoggingFilter} bean
     */
    @Bean
    public RequestLoggingFilter requestLoggingFilter() {
        return new RequestLoggingFilter(logRequestsEnabled);
    }

    // ── OllamaChatModel beans ─────────────────────────────────────────────────

    /**
     * Planner: derived from the backend with {@code role=plan}.
     * Mac Pro (10.0.1.250:11434) — default model: llama3.2
     *
     * @return the planner {@link OllamaChatModel} bean
     */
    @Bean
    public OllamaChatModel plannerModel() {
        BackendProperties b = backendsConfig.findByRole("plan")
                .orElseThrow(() -> new IllegalStateException(
                        "No backend with role='plan' configured in backends[*].*"));
        log.info("ClusterConfig: plannerModel → {} @ {}", b.getDefaultModel(), b.getUrl());
        return OllamaChatModel.builder()
                .baseUrl(b.getUrl())
                .modelName(b.getDefaultModel())
                .timeout(parseDuration(b.getTimeout()))
                .build();
    }

    /**
     * Coder: derived from the backend with {@code role=code}.
     * 2018 Mac Mini (10.0.1.248:11434) — default model: qwen2.5-coder:32b
     *
     * @return the coder {@link OllamaChatModel} bean
     */
    @Bean
    public OllamaChatModel coderModel() {
        BackendProperties b = backendsConfig.findByRole("code")
                .orElseThrow(() -> new IllegalStateException(
                        "No backend with role='code' configured in backends[*].*"));
        log.info("ClusterConfig: coderModel → {} @ {}", b.getDefaultModel(), b.getUrl());
        return OllamaChatModel.builder()
                .baseUrl(b.getUrl())
                .modelName(b.getDefaultModel())
                .timeout(parseDuration(b.getTimeout()))
                .logRequests(true)
                .build();
    }

    /**
     * Critic 1: derived from the first backend with {@code role=review}.
     * Intel Mini #1 (10.0.1.252:11434) — default model: mistral:7b
     *
     * @return the critic-1 {@link OllamaChatModel} bean
     */
    @Bean
    public OllamaChatModel critic1Model() {
        BackendProperties b = backendsConfig.findByRole("review")
                .orElseThrow(() -> new IllegalStateException(
                        "No backend with role='review' configured in backends[*].*"));
        log.info("ClusterConfig: critic1Model → {} @ {}", b.getDefaultModel(), b.getUrl());
        return OllamaChatModel.builder()
                .baseUrl(b.getUrl())
                .modelName(b.getDefaultModel())
                .timeout(parseDuration(b.getTimeout()))
                .logRequests(true)
                .build();
    }

    /**
     * Critic 2: derived from the second backend with {@code role=review}.
     * Intel Mini #2 (10.0.1.253:11434) — default model: deepseek-coder:6.7b
     *
     * @return the critic-2 {@link OllamaChatModel} bean
     */
    @Bean
    public OllamaChatModel critic2Model() {
        List<BackendProperties> reviewBackends = backendsConfig.findByType("ollama").stream()
                .filter(b -> "review".equals(b.getRole()))
                .toList();
        if (reviewBackends.size() < 2) {
            throw new IllegalStateException(
                    "critic2Model requires at least two backends with role='review' in backends[*].*");
        }
        BackendProperties b = reviewBackends.get(1);
        log.info("ClusterConfig: critic2Model → {} @ {}", b.getDefaultModel(), b.getUrl());
        return OllamaChatModel.builder()
                .baseUrl(b.getUrl())
                .modelName(b.getDefaultModel())
                .timeout(parseDuration(b.getTimeout()))
                .logRequests(true)
                .build();
    }

    /**
     * Fast / RAG: derived from the backend with {@code role=fast}.
     * M4 Mini native Ollama (10.0.1.251:11434) — default model: qwen2.5:7b
     *
     * <p>numCtx=8192 gives room for the system prompt + RAG chunks + user turn + response.</p>
     *
     * @return the fast {@link OllamaChatModel} bean (shared by FastAgent and RagAgent)
     */
    @Bean
    public OllamaChatModel fastModel() {
        BackendProperties b = fastBackend();
        log.info("ClusterConfig: fastModel → {} @ {}", b.getDefaultModel(), b.getUrl());
        return OllamaChatModel.builder()
                .baseUrl(b.getUrl())
                .modelName(b.getDefaultModel())
                .timeout(parseDuration(b.getTimeout()))
                .numCtx(8192)
                .numPredict(2048)
                .logRequests(true)
                .build();
    }

    // ── Qdrant ────────────────────────────────────────────────────────────────

    /**
     * Single shared Qdrant gRPC client.
     * checkCompatibility=false suppresses the startup WARN when Qdrant is not yet running.
     *
     * @return the shared {@link QdrantClient} bean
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
     *
     * @param qdrantClient the shared Qdrant client
     * @return the planner {@link ContentRetriever} bean
     */
    @Bean
    public ContentRetriever plannerRetriever(QdrantClient qdrantClient) {
        return buildRetriever(qdrantClient, plannerMaxResults, plannerMinScore);
    }

    /**
     * Coder retriever — minScore=0.75, maxResults=5.
     *
     * @param qdrantClient the shared Qdrant client
     * @return the coder {@link ContentRetriever} bean
     */
    @Bean
    public ContentRetriever coderRetriever(QdrantClient qdrantClient) {
        return buildRetriever(qdrantClient, coderMaxResults, coderMinScore);
    }

    /**
     * RAG retriever — minScore=0.65, maxResults=8.
     *
     * @param qdrantClient the shared Qdrant client
     * @return the RAG {@link ContentRetriever} bean
     */
    @Bean
    public ContentRetriever ragRetriever(QdrantClient qdrantClient) {
        return buildRetriever(qdrantClient, ragMaxResults, ragMinScore);
    }

    // ── Private helpers ───────────────────────────────────────────────────────

    /** Returns the first backend configured with {@code role=fast}. */
    private BackendProperties fastBackend() {
        return backendsConfig.findByRole("fast")
                .orElseThrow(() -> new IllegalStateException(
                        "No backend with role='fast' configured in backends[*].*"));
    }

    /**
     * Shared factory — builds an {@link EmbeddingStoreContentRetriever} wrapped in
     * a {@link FallbackContentRetriever} that returns an empty list rather than
     * propagating Qdrant errors to the agent.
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
     * Wraps a {@link ContentRetriever} so that any exception during retrieval is caught,
     * logged at WARN level, and treated as "no relevant documents found".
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
     * Parses a duration string in the form {@code "Ns"} (e.g. {@code "60s"})
     * into a {@link Duration}. Falls back to 60 seconds on parse failure.
     */
    private Duration parseDuration(String value) {
        if (value != null && value.endsWith("s")) {
            try {
                return Duration.ofSeconds(Long.parseLong(value.substring(0, value.length() - 1)));
            } catch (NumberFormatException ignored) {}
        }
        return Duration.ofSeconds(60);
    }
}
