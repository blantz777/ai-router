package com.lantz.airouter.config;

import dev.langchain4j.model.ollama.OllamaChatModel;
import dev.langchain4j.rag.content.retriever.ContentRetriever;
import dev.langchain4j.rag.content.retriever.EmbeddingStoreContentRetriever;
import dev.langchain4j.store.embedding.qdrant.QdrantEmbeddingStore;
import dev.langchain4j.model.embedding.onnx.allminilml6v2.AllMiniLmL6V2EmbeddingModel;
import io.qdrant.client.QdrantClient;
import io.qdrant.client.QdrantGrpcClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;
import java.util.Map;

@Configuration
public class ClusterConfig {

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
    private String exoUrl;
    @Value("${langchain4j.ollama.chat-model.model-name}")
    private String exoModel;
    @Value("${langchain4j.ollama.chat-model.timeout}")
    private String exoTimeout;

    @Value("${qdrant.host}")
    private String qdrantHost;
    @Value("${qdrant.port}")
    private int qdrantPort;
    @Value("${qdrant.collection}")
    private String qdrantCollection;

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
                .build();
    }

    /** Critic 1: mistral:7b on Intel Mini #1 (10.0.1.252:11434) — correctness, bugs, edge cases */
    @Bean
    public OllamaChatModel critic1Model() {
        return OllamaChatModel.builder()
                .baseUrl(mini1Url)
                .modelName(mini1Model)
                .timeout(parseDuration(mini1Timeout))
                .build();
    }

    /** Critic 2: deepseek-coder:6.7b on Intel Mini #2 (10.0.1.253:11434) — quality, patterns, security */
    @Bean
    public OllamaChatModel critic2Model() {
        return OllamaChatModel.builder()
                .baseUrl(mini2Url)
                .modelName(mini2Model)
                .timeout(parseDuration(mini2Timeout))
                .build();
    }

    /**
     * Fast / RAG: llama3.2:8b on M4 Mini via Exo (:52415).
     * Declared as an explicit named bean so EXPLICIT-wired @AiService interfaces
     * (FastAgent, RagAgent) can reference it by name. The auto-configured
     * OllamaChatModel bean also points here but cannot be referenced by a stable
     * name in @AiService(chatModel = "...").
     */
    @Bean
    public OllamaChatModel fastModel() {
        return OllamaChatModel.builder()
                .baseUrl(exoUrl)
                .modelName(exoModel)
                .timeout(parseDuration(exoTimeout))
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
                // Claude Code always sends its own model name in every request; these
                // entries exist only to avoid registry-miss log spam. All Claude models
                // map to "fast" so requests reach FastAgent, the only agent with @Tool
                // support. The LLM then decides whether to call a tool (image gen,
                // code review, etc.) or respond directly. Routing to a specialist agent
                // here would bypass tools entirely — the Ollama model name entries below
                // are the right way to explicitly target a specialist.
                Map.entry("claude-opus-4-5",    "fast"),
                Map.entry("claude-opus-4-6",    "fast"),
                Map.entry("claude-sonnet-4-5",  "fast"),
                Map.entry("claude-sonnet-4-6",  "fast"),
                Map.entry("claude-haiku-4-5",   "fast"),
                // ── Ollama model names ────────────────────────────────────────────────
                Map.entry("llama3:70b",              "plan"),
                Map.entry("llama3:70b-q4_k_m",       "plan"),
                Map.entry("qwen2.5-coder:32b",       "code"),
                Map.entry("qwen2.5-coder:32b-q4",    "code"),
                Map.entry("mistral:7b",              "review"),
                Map.entry("deepseek-coder:6.7b",     "review"),
                Map.entry("llama3.2:8b",             "fast"),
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

    /** Qdrant-backed content retriever for the RAG agent */
    @Bean
    public ContentRetriever contentRetriever() {
        // Build the Qdrant client manually so we can pass checkCompatibility=false.
        // Without this, QdrantGrpcClient tries to fetch the server version at startup
        // and logs a WARN when it can't reach the server (e.g. during CI or cold boot).
        // Signature: newBuilder(host, port, useTls, checkCompatibility)
        QdrantGrpcClient grpcClient = QdrantGrpcClient
                .newBuilder(qdrantHost, qdrantPort, false, false)
                .build();
        QdrantClient qdrantClient = new QdrantClient(grpcClient);

        QdrantEmbeddingStore store = QdrantEmbeddingStore.builder()
                .client(qdrantClient)
                .collectionName(qdrantCollection)
                .build();

        return EmbeddingStoreContentRetriever.builder()
                .embeddingStore(store)
                .embeddingModel(new AllMiniLmL6V2EmbeddingModel())
                .maxResults(5)
                .minScore(0.7)
                .build();
    }

    private Duration parseDuration(String value) {
        // Handles "60s", "120s", "180s" format from properties
        if (value.endsWith("s")) {
            return Duration.ofSeconds(Long.parseLong(value.substring(0, value.length() - 1)));
        }
        return Duration.ofSeconds(60);
    }
}
