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
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Map;

@Configuration
public class ClusterConfig {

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
     * @AiService agents, preserving system prompts and session memory for all paths.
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
     * Lowest threshold + most results: the dedicated Q&A agent wants broad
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

    private Duration parseDuration(String value) {
        // Handles "60s", "120s", "180s" format from properties
        if (value.endsWith("s")) {
            return Duration.ofSeconds(Long.parseLong(value.substring(0, value.length() - 1)));
        }
        return Duration.ofSeconds(60);
    }
}
