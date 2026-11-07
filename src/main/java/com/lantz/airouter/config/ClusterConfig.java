package com.lantz.airouter.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.lantz.airouter.agents.StrongAgent;
import com.lantz.airouter.classifier.FollowUp;
import com.lantz.airouter.rag.TeiScoringModel;
import com.lantz.airouter.registry.BackendRegistry;
import com.lantz.airouter.utils.ClusterMcpTools;
import com.lantz.mcpclient.ExternalMcpRegistry;
import com.lantz.mcpserver.pojo.ToolDefinition;
import com.lantz.protocol.interfaces.LocalConfig;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.memory.chat.ChatMemoryProvider;
import dev.langchain4j.model.embedding.onnx.allminilml6v2.AllMiniLmL6V2EmbeddingModel;
import dev.langchain4j.model.ollama.OllamaChatModel;
import dev.langchain4j.model.ollama.OllamaStreamingChatModel;
import dev.langchain4j.rag.content.Content;
import dev.langchain4j.rag.content.retriever.ContentRetriever;
import dev.langchain4j.rag.query.Query;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.tool.ToolArgumentsErrorHandler;
import dev.langchain4j.service.tool.ToolExecutionErrorHandler;
import dev.langchain4j.service.tool.ToolExecutor;
import io.qdrant.client.QdrantClient;
import io.qdrant.client.QdrantGrpcClient;
import io.qdrant.client.grpc.Points.ScoredPoint;
import io.qdrant.client.grpc.Points.SearchPoints;
import io.qdrant.client.grpc.Points.WithPayloadSelector;
import io.qdrant.client.grpc.Points.WithVectorsSelector;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Spring configuration for the private AI cluster.
 *
 * <p>Provides all infrastructure beans required by the five LangChain4j agents. All backend
 * coordinates (URL, model name, timeout) are read from the {@code backends[*].*} property block via
 * {@link BackendConfig} — no per-node {@code @Value} fields remain.
 *
 * <ul>
 *   <li>{@code OllamaChatModel} beans — one per agent, each derived from the matching backend entry
 *       in {@link BackendConfig}.
 *   <li>{@code ContentRetriever} beans — Qdrant-backed embedding retrievers.
 *   <li>{@code QdrantClient} — single shared gRPC connection.
 * </ul>
 *
 * <p>Also implements {@link LocalConfig} to supply the model catalogue, system message, and default
 * model coordinates to the protocol layer. {@link #getModelsList()} delegates to {@link
 * BackendRegistry#allModels()} so the catalogue reflects the live set of discovered models.
 */
@Configuration
// Config aggregator: a @Configuration class legitimately holds many bean/config fields.
@SuppressWarnings("PMD.TooManyFields")
public class ClusterConfig implements LocalConfig {

  /** Required by Spring for {@code @Autowired} field injection. */
  public ClusterConfig() {}

  private static final Logger log = LoggerFactory.getLogger(ClusterConfig.class);
  private static final int REQUIRED_REVIEW_BACKENDS = 2;

  private static final String REVIEW = "review";

  /** Message StrongAgent's model sees when a tool fails (the exception text is not exposed). */
  static final String STRONG_TOOL_FAILED =
      "The tool call failed. Continue without its result and tell the user that the tool was"
          + " unavailable.";

  @Autowired private BackendConfig backendConfig;
  @Autowired private BackendRegistry backendRegistry;
  @Autowired private ExternalMcpRegistry externalMcpRegistry;
  @Autowired private com.lantz.airouter.plugins.PluginRegistry pluginRegistry;
  @Autowired private com.lantz.airouter.skills.SkillRegistry skillRegistry;
  @Autowired private QdrantConfig qdrantConfig;
  @Autowired private RerankerConfig rerankerConfig;
  @Autowired private RetrieverConfig retrieverConfig;

  // ── LocalConfig ───────────────────────────────────────────────────────────

  /**
   * Returns the live model catalogue from the {@link BackendRegistry}. The list grows automatically
   * as models are added to any backend node.
   *
   * <p>Short role aliases (planner, coder, etc.) are appended so clients always see them regardless
   * of what Ollama reports.
   */
  @Override
  public String[][] getModelsList() {
    // Live models from registry
    final List<String[]> models = new java.util.ArrayList<>(backendRegistry.allModels());

    // Static role shortcuts — always advertise these (must mirror SHORT_ALIASES in ClusterService)
    models.add(new String[] {"planner", "Shortcut → Planner agent (plan role)"});
    models.add(new String[] {"coder", "Shortcut → Coder agent (code role)"});
    models.add(new String[] {"critic", "Shortcut → parallel Critic (review role)"});
    models.add(new String[] {REVIEW, "Shortcut → parallel Critic (review role)"});
    models.add(new String[] {"rag", "Shortcut → RAG agent (rag role)"});
    models.add(new String[] {"documents", "Shortcut → RAG agent (rag role)"});
    models.add(new String[] {"fast", "Shortcut → FastAgent"});
    models.add(new String[] {"brainiac", "Shortcut → StrongAgent (high-capability)"});
    models.add(new String[] {"vision", "Shortcut → vision-capable passthrough"});
    models.add(new String[] {"groq", "Shortcut → Groq cloud (Llama)"});
    models.add(new String[] {"gemini", "Shortcut → Gemini cloud"});
    models.add(new String[] {"anthropic", "Shortcut → Anthropic cloud (Claude)"});
    models.add(new String[] {"auto", "Default — PromptClassifier selects route"});

    return models.toArray(new String[0][]);
  }

  /**
   * {@inheritDoc}
   *
   * <p>Combines tools from {@code mcp.http.servers[*]}/bundled MCP jars ({@link
   * ExternalMcpRegistry}) with tools from statically configured plugins ({@link
   * com.lantz.airouter.plugins.PluginRegistry}).
   */
  @Override
  public List<ToolDefinition> allToolDefinitions() {
    final List<ToolDefinition> combined = new ArrayList<>(externalMcpRegistry.allToolDefinitions());
    combined.addAll(pluginRegistry.allToolDefinitions());
    return combined;
  }

  /** {@inheritDoc} */
  @Override
  public String buildPromptMessage(final ToolDefinition tool, final JsonNode args) {
    return externalMcpRegistry.buildPromptMessage(tool, args);
  }

  /** Returns the base URL of the fast backend. */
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
   * System prompt for FastAgent and the direct Ollama streaming path. Keep in sync with the
   * {@code @SystemMessage} on {@link com.lantz.airouter.agents.FastAgent}.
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
                - Never invent specific facts: do not fabricate names, dates, version numbers, \
                URLs, statistics, or technical details you are not certain of. If you do not \
                know something with confidence, say so directly rather than guessing.
                """
        + skillRegistry.catalogForSystemPrompt();
  }

  // ── Request logging ───────────────────────────────────────────────────────

  @Value("${logging.requests.enabled:true}")
  private boolean logRequestsEnabled;

  /**
   * Logs every inbound HTTP request at INFO level: method, URI, first 4 KB of body. Set {@code
   * logging.requests.enabled=false} in application.properties to silence.
   *
   * @return the configured {@link RequestLoggingFilter} bean
   */
  @Bean
  public RequestLoggingFilter requestLoggingFilter() {
    return new RequestLoggingFilter(logRequestsEnabled);
  }

  // ── OllamaChatModel beans ─────────────────────────────────────────────────

  /**
   * Planner: derived from the backend with {@code role=plan}. Mac Pro (10.0.1.250:11434) — default
   * model: llama3.2
   *
   * @return the planner {@link OllamaChatModel} bean
   */
  @Bean
  public OllamaChatModel plannerModel() {
    final BackendConfig.Entry backend =
        backendConfig
            .findByRole("plan")
            .orElseThrow(
                () ->
                    new IllegalStateException(
                        "No backend with role='plan' configured in backends[*].*"));
    log.info("ClusterConfig: plannerModel → {} @ {}", backend.getDefaultModel(), backend.getUrl());
    return OllamaChatModel.builder()
        .baseUrl(backend.getUrl())
        .modelName(backend.getDefaultModel())
        .timeout(parseDuration(backend.getTimeout()))
        .temperature(0.3)
        .topP(0.85)
        .truncate(false)
        .build();
  }

  /**
   * Coder: derived from the backend with {@code role=code}. M1 Ultra 64GB (10.0.1.246:11434) —
   * default model: qwen3.8:27b-mlx
   *
   * <p>Thinking is disabled: qwen3.8 thinks by default, and reasoning tokens would count against
   * numPredict and truncate the answer. Harmless on non-thinking models.
   *
   * @return the coder {@link OllamaChatModel} bean
   */
  @Bean
  public OllamaChatModel coderModel() {
    final BackendConfig.Entry backend =
        backendConfig
            .findByRole("code")
            .orElseThrow(
                () ->
                    new IllegalStateException(
                        "No backend with role='code' configured in backends[*].*"));
    log.info("ClusterConfig: coderModel → {} @ {}", backend.getDefaultModel(), backend.getUrl());
    return OllamaChatModel.builder()
        .baseUrl(backend.getUrl())
        .modelName(backend.getDefaultModel())
        .timeout(parseDuration(backend.getTimeout()))
        .numCtx(16384)
        .numPredict(4096)
        .think(false)
        .temperature(0.1)
        .logRequests(true)
        .truncate(false)
        .build();
  }

  /**
   * Streaming variant of {@link #coderModel()} — same node, model, and options but returns a {@link
   * OllamaStreamingChatModel}. Used by {@link com.lantz.airouter.agents.CoderAgent} so that tokens
   * flow back to the router as they are generated; this prevents read-timeout failures on long
   * generations and allows Ollama to detect a dropped connection promptly.
   *
   * <p>numCtx=16384 gives room for the 6 144-token session memory + system prompt + full source
   * file + response. numPredict=4096 fits a full class plus its tests; qwen3.8 is more thorough
   * than qwen2.5-coder and hit the old 1536 cap mid-test-class in the side-by-side smoke test.
   *
   * @return the coder {@link OllamaStreamingChatModel} bean
   */
  @Bean
  public OllamaStreamingChatModel coderStreamingModel() {
    final BackendConfig.Entry backend =
        backendConfig
            .findByRole("code")
            .orElseThrow(
                () ->
                    new IllegalStateException(
                        "No backend with role='code' configured in backends[*].*"));
    log.info(
        "ClusterConfig: coderStreamingModel → {} @ {}",
        backend.getDefaultModel(),
        backend.getUrl());
    return OllamaStreamingChatModel.builder()
        .baseUrl(backend.getUrl())
        .modelName(backend.getDefaultModel())
        .timeout(parseDuration(backend.getTimeout()))
        .numCtx(16384)
        .numPredict(4096)
        .think(false)
        .temperature(0.1)
        .logRequests(true)
        .truncate(false)
        .build();
  }

  /**
   * Critic 1: derived from the first backend with {@code role=review}. M2 Max (10.0.1.247:11434) —
   * default model: qwen3.6:35b-mlx
   *
   * <p>Thinking is disabled: qwen3.6 reasons by default, and with numPredict=2048 the reasoning
   * used the whole budget — every review came back empty ({@code done_reason=length}, no content).
   * Harmless on non-thinking models.
   *
   * @return the critic-1 {@link OllamaChatModel} bean
   */
  @Bean
  public OllamaChatModel critic1Model() {
    final BackendConfig.Entry backend =
        backendConfig
            .findByRole(REVIEW)
            .orElseThrow(
                () ->
                    new IllegalStateException(
                        "No backend with role='review' configured in backends[*].*"));
    log.info("ClusterConfig: critic1Model → {} @ {}", backend.getDefaultModel(), backend.getUrl());
    return OllamaChatModel.builder()
        .baseUrl(backend.getUrl())
        .modelName(backend.getDefaultModel())
        .timeout(parseDuration(backend.getTimeout()))
        .numCtx(8192)
        .numPredict(2048)
        .think(false)
        .temperature(0.1)
        .logRequests(true)
        .truncate(false)
        .build();
  }

  /**
   * Streaming variant of {@link #critic1Model()} — same node and model. Used by {@link
   * com.lantz.airouter.agents.Critic1Agent} to prevent read-timeout failures on slow hardware.
   *
   * <p>numCtx=8192 gives room for the system prompt + full source file + response. numPredict=2048
   * allows a thorough multi-issue review with severity labels and suggested fixes; thinking is off
   * so the budget goes to the review itself.
   *
   * @return the critic-1 {@link OllamaStreamingChatModel} bean
   */
  @Bean
  public OllamaStreamingChatModel critic1StreamingModel() {
    final BackendConfig.Entry backend =
        backendConfig
            .findByRole(REVIEW)
            .orElseThrow(
                () ->
                    new IllegalStateException(
                        "No backend with role='review' configured in backends[*].*"));
    log.info(
        "ClusterConfig: critic1StreamingModel → {} @ {}",
        backend.getDefaultModel(),
        backend.getUrl());
    return OllamaStreamingChatModel.builder()
        .baseUrl(backend.getUrl())
        .modelName(backend.getDefaultModel())
        .timeout(parseDuration(backend.getTimeout()))
        .numCtx(8192)
        .numPredict(2048)
        .think(false)
        .temperature(0.1)
        .logRequests(true)
        .truncate(false)
        .build();
  }

  /**
   * Critic 2: derived from the second backend with {@code role=review}. M2 Max (10.0.1.247:11434) —
   * default model: qwen3.6:35b-mlx
   *
   * <p>Thinking is disabled: qwen3.6 reasons by default, and with numPredict=2048 the reasoning
   * used the whole budget — every review came back empty ({@code done_reason=length}, no content).
   * Harmless on non-thinking models.
   *
   * @return the critic-2 {@link OllamaChatModel} bean
   */
  @Bean
  public OllamaChatModel critic2Model() {
    final List<BackendConfig.Entry> reviewBackends =
        backendConfig.findByType("ollama").stream()
            .filter(backend -> REVIEW.equals(backend.getRole()))
            .toList();
    if (reviewBackends.size() < REQUIRED_REVIEW_BACKENDS) {
      throw new IllegalStateException(
          "critic2Model requires at least two backends with role='review' in backends[*].*");
    }
    final BackendConfig.Entry backend = reviewBackends.get(1);
    log.info("ClusterConfig: critic2Model → {} @ {}", backend.getDefaultModel(), backend.getUrl());
    return OllamaChatModel.builder()
        .baseUrl(backend.getUrl())
        .modelName(backend.getDefaultModel())
        .timeout(parseDuration(backend.getTimeout()))
        .numCtx(8192)
        .numPredict(2048)
        .think(false)
        .temperature(0.1)
        .logRequests(true)
        .truncate(false)
        .build();
  }

  /**
   * Streaming variant of {@link #critic2Model()} — same node and model. Used by {@link
   * com.lantz.airouter.agents.Critic2Agent} to prevent read-timeout failures on slow hardware.
   *
   * <p>numCtx=8192 gives room for the system prompt + full source file + response. numPredict=2048
   * allows a thorough multi-issue review with severity labels and suggested fixes; thinking is off
   * so the budget goes to the review itself.
   *
   * @return the critic-2 {@link OllamaStreamingChatModel} bean
   */
  @Bean
  public OllamaStreamingChatModel critic2StreamingModel() {
    final List<BackendConfig.Entry> reviewBackends =
        backendConfig.findByType("ollama").stream()
            .filter(backend -> REVIEW.equals(backend.getRole()))
            .toList();
    if (reviewBackends.size() < REQUIRED_REVIEW_BACKENDS) {
      throw new IllegalStateException(
          "critic2StreamingModel requires at least two backends with role='review' in backends[*].*");
    }
    final BackendConfig.Entry backend = reviewBackends.get(1);
    log.info(
        "ClusterConfig: critic2StreamingModel → {} @ {}",
        backend.getDefaultModel(),
        backend.getUrl());
    return OllamaStreamingChatModel.builder()
        .baseUrl(backend.getUrl())
        .modelName(backend.getDefaultModel())
        .timeout(parseDuration(backend.getTimeout()))
        .numCtx(8192)
        .numPredict(2048)
        .think(false)
        .temperature(0.1)
        .logRequests(true)
        .truncate(false)
        .build();
  }

  /**
   * Strong: derived from the backend with {@code role=strong}. Mac Studio (10.0.1.247:11434) —
   * default model: qwen3:30b-a3b.
   *
   * <p>Higher token budget (numCtx=32768) to support deep reasoning chains and long context inputs.
   * numPredict=4096 allows thorough multi-step analysis.
   *
   * @return the strong {@link OllamaChatModel} bean used by StrongAgent
   */
  @Bean
  public OllamaChatModel strongModel() {
    final BackendConfig.Entry backend =
        backendConfig
            .findByRole("brainiac")
            .orElseThrow(
                () ->
                    new IllegalStateException(
                        "No backend with role='brainiac' configured in backends[*].*"));
    log.info("ClusterConfig: strongModel → {} @ {}", backend.getDefaultModel(), backend.getUrl());
    return OllamaChatModel.builder()
        .baseUrl(backend.getUrl())
        .modelName(backend.getDefaultModel())
        .timeout(parseDuration(backend.getTimeout()))
        .numCtx(32768)
        .numPredict(4096)
        .temperature(0.3)
        .topP(0.85)
        .logRequests(true)
        .truncate(false)
        .build();
  }

  /**
   * Streaming twin of {@link #strongModel()} (same backend and settings), so brainiac answers can
   * stream instead of arriving whole after up to a minute.
   *
   * @return the strong {@link OllamaStreamingChatModel} bean used by {@code StrongAgent.chatStream}
   */
  @Bean
  public OllamaStreamingChatModel strongStreamingModel() {
    final BackendConfig.Entry backend =
        backendConfig
            .findByRole("brainiac")
            .orElseThrow(
                () ->
                    new IllegalStateException(
                        "No backend with role='brainiac' configured in backends[*].*"));
    return OllamaStreamingChatModel.builder()
        .baseUrl(backend.getUrl())
        .modelName(backend.getDefaultModel())
        .timeout(parseDuration(backend.getTimeout()))
        .numCtx(32768)
        .numPredict(4096)
        .temperature(0.3)
        .topP(0.85)
        .logRequests(true)
        .truncate(false)
        .build();
  }

  /**
   * Builds the {@link StrongAgent} with a dynamically resolved tool list.
   *
   * <p>Tools are sourced from {@link ClusterMcpTools#llmTools()}: any {@code RouterTool} whose
   * {@code usage()} is {@code LLM} or {@code BOTH} is included, already converted to the {@code
   * ToolSpecification}/{@code ToolExecutor} pairs LangChain4j's {@code AiServices.tools(Map)}
   * expects. This replaces the static {@code tools = "webSearchTool"} annotation, so the tool set
   * grows automatically as new tools declare {@code BOTH} or {@code LLM} usage.
   *
   * <p>Tool error handling is explicit (LangChain4j warns at startup otherwise, and its defaults
   * are due to change): bad arguments go back to the model so it can retry, and a failing tool
   * sends the model a generic message rather than the raw exception text — which can carry internal
   * details (URLs, paths, downstream responses) — so the answer still completes without that tool.
   *
   * @param strongModel strong-model chat backend (qwen3:30b-a3b on Mac Studio)
   * @param strongStreamingModel streaming twin of {@code strongModel}
   * @param strongMemoryProvider per-session memory for the strong agent
   * @param generalRetriever Qdrant-backed retriever shared with the strong agent
   * @param clusterMcpTools source of {@link ClusterMcpTools#llmTools()}
   * @return the configured {@link StrongAgent} proxy
   */
  @Bean
  public StrongAgent strongAgent(
      @org.springframework.beans.factory.annotation.Qualifier("strongModel")
          OllamaChatModel strongModel,
      @org.springframework.beans.factory.annotation.Qualifier("strongStreamingModel")
          OllamaStreamingChatModel strongStreamingModel,
      @org.springframework.beans.factory.annotation.Qualifier("strongMemoryProvider")
          ChatMemoryProvider strongMemoryProvider,
      @org.springframework.beans.factory.annotation.Qualifier("generalRetriever")
          ContentRetriever generalRetriever,
      ClusterMcpTools clusterMcpTools) {
    final Map<ToolSpecification, ToolExecutor> tools = clusterMcpTools.llmTools();
    log.info(
        "ClusterConfig: strongAgent wired with {} LLM tool(s): {}",
        tools.size(),
        tools.keySet().stream().map(ToolSpecification::name).toList());
    return AiServices.builder(StrongAgent.class)
        .chatModel(strongModel)
        .streamingChatModel(strongStreamingModel)
        .chatMemoryProvider(strongMemoryProvider)
        .contentRetriever(generalRetriever)
        .tools(tools)
        .toolArgumentsErrorHandler(ToolArgumentsErrorHandler.sendExceptionMessageToLlm())
        .toolExecutionErrorHandler(
            ToolExecutionErrorHandler.sendGenericMessageToLlmUnlessVisibleToLlm(STRONG_TOOL_FAILED))
        .build();
  }

  /**
   * Fast / RAG: derived from the backend with {@code role=fast}. M1 Ultra 128GB Ollama
   * (defiant.blantz.net:11434) — default model: qwen3.5:4b
   *
   * <p>numCtx=8192 gives room for the system prompt + RAG chunks + user turn + response. Thinking
   * is disabled: this is the latency-sensitive path, and qwen3.5 would otherwise reason before
   * answering. Harmless on non-thinking models.
   *
   * @return the fast {@link OllamaChatModel} bean (shared by FastAgent and RagAgent)
   */
  @Bean
  public OllamaChatModel fastModel() {
    final BackendConfig.Entry backend = fastBackend();
    log.info("ClusterConfig: fastModel → {} @ {}", backend.getDefaultModel(), backend.getUrl());
    return OllamaChatModel.builder()
        .baseUrl(backend.getUrl())
        .modelName(backend.getDefaultModel())
        .timeout(parseDuration(backend.getTimeout()))
        .numCtx(8192)
        .numPredict(2048)
        .think(false)
        .temperature(0.5)
        .logRequests(true)
        .truncate(false)
        .build();
  }

  /**
   * Streaming twin of {@link #fastModel()} — same backend, model and settings — for {@link
   * com.lantz.airouter.agents.RagAgent#answerStream}, so a RAG answer reaches streaming clients as
   * it is written instead of all at once.
   *
   * @return the fast {@link OllamaStreamingChatModel} bean
   */
  @Bean
  public OllamaStreamingChatModel fastStreamingModel() {
    final BackendConfig.Entry backend = fastBackend();
    log.info(
        "ClusterConfig: fastStreamingModel → {} @ {}", backend.getDefaultModel(), backend.getUrl());
    return OllamaStreamingChatModel.builder()
        .baseUrl(backend.getUrl())
        .modelName(backend.getDefaultModel())
        .timeout(parseDuration(backend.getTimeout()))
        .numCtx(8192)
        .numPredict(2048)
        .think(false)
        .temperature(0.5)
        .logRequests(true)
        .truncate(false)
        .build();
  }

  // ── Qdrant ────────────────────────────────────────────────────────────────

  /**
   * Single shared AllMiniLmL6V2 ONNX embedding model (384-dim cosine vectors). Pre-initialized here
   * with a warmup embedding so the first real request does not pay the model load cost.
   *
   * @return the shared {@link AllMiniLmL6V2EmbeddingModel} bean
   */
  @Bean
  public AllMiniLmL6V2EmbeddingModel embeddingModel() {
    log.info("ClusterConfig: initializing AllMiniLmL6V2 embedding model");
    long t = System.currentTimeMillis();
    AllMiniLmL6V2EmbeddingModel model = new AllMiniLmL6V2EmbeddingModel();
    float[] test = model.embed("warmup").content().vector();
    log.info(
        "ClusterConfig: embedding model ready — vector dim={} in {}ms",
        test.length,
        System.currentTimeMillis() - t);
    return model;
  }

  /**
   * Single shared Qdrant gRPC client. checkCompatibility=false suppresses the startup WARN when
   * Qdrant is not yet running; an API key is applied only when configured.
   *
   * @return the shared {@link QdrantClient} bean
   */
  @Bean
  public QdrantClient qdrantClient() {
    final QdrantGrpcClient.Builder builder =
        QdrantGrpcClient.newBuilder(qdrantConfig.getHost(), qdrantConfig.getPort(), false, false);
    final String apiKey = qdrantConfig.getApiKey();
    if (apiKey != null && !apiKey.isBlank()) {
      builder.withApiKey(apiKey);
    }
    builder.withTimeout(Duration.ofSeconds(qdrantConfig.getTimeoutSeconds()));
    return new QdrantClient(builder.build());
  }

  /**
   * Planner retriever — minScore=0.72, maxResults=5.
   *
   * @param qdrantClient the shared Qdrant client
   * @param embeddingModel the embedding model used to vectorise the query when retrieving planner
   *     context
   * @return the planner {@link ContentRetriever} bean
   */
  @Bean
  public ContentRetriever plannerRetriever(
      final QdrantClient qdrantClient, final AllMiniLmL6V2EmbeddingModel embeddingModel) {
    return buildRetriever(
        qdrantClient,
        embeddingModel,
        retrieverConfig.getPlanner().getMaxResults(),
        retrieverConfig.getPlanner().getMinScore(),
        buildScoringModel());
  }

  /**
   * RAG retriever — minScore=0.65, maxResults=8.
   *
   * @param qdrantClient the shared Qdrant client
   * @param embeddingModel the embedding model used to vectorise the query when retrieving
   *     knowledge-base context
   * @return the RAG {@link ContentRetriever} bean
   */
  @Bean
  public ContentRetriever ragRetriever(
      final QdrantClient qdrantClient, final AllMiniLmL6V2EmbeddingModel embeddingModel) {
    final ContentRetriever retriever =
        buildRetriever(
            qdrantClient,
            embeddingModel,
            retrieverConfig.getRag().getMaxResults(),
            retrieverConfig.getRag().getMinScore(),
            buildScoringModel());
    // With no chunks LangChain4j injects nothing, and the 4B model answered from memory — e.g.
    // "Baeldung covers lifecycle annotations such as @New and @Inserted", which don't exist.
    // Telling it explicitly lets RagAgent's "say so if it isn't in the documents" rule apply.
    return query -> {
      final List<Content> found = retriever.retrieve(query);
      return found.isEmpty() ? List.of(Content.from(NO_MATCHING_DOCUMENTS)) : found;
    };
  }

  /** What RagAgent is given when no knowledge-base chunk survived retrieval and reranking. */
  static final String NO_MATCHING_DOCUMENTS =
      "No document in the knowledge base matched this question.";

  /**
   * General-purpose retriever using the {@code general} minScore/maxResults thresholds.
   *
   * @param qdrantClient the shared Qdrant client
   * @param embeddingModel the embedding model used to vectorise the query when retrieving general
   *     context
   * @return the general {@link ContentRetriever} bean
   */
  @Bean
  public ContentRetriever generalRetriever(
      final QdrantClient qdrantClient, final AllMiniLmL6V2EmbeddingModel embeddingModel) {
    log.info(
        "ClusterConfig: generalRetriever created minScore={} maxResults={}",
        retrieverConfig.getGeneral().getMinScore(),
        retrieverConfig.getGeneral().getMaxResults());
    return buildRetriever(
        qdrantClient,
        embeddingModel,
        retrieverConfig.getGeneral().getMaxResults(),
        retrieverConfig.getGeneral().getMinScore(),
        buildScoringModel());
  }

  // ── Private helpers ───────────────────────────────────────────────────────

  /** Returns the first backend configured with {@code role=fast}. */
  private BackendConfig.Entry fastBackend() {
    return backendConfig
        .findByRole("fast")
        .orElseThrow(
            () ->
                new IllegalStateException(
                    "No backend with role='fast' configured in backends[*].*"));
  }

  /** Returns a {@link TeiScoringModel} when reranking is enabled, or {@code null} otherwise. */
  private TeiScoringModel buildScoringModel() {
    final String baseUrl = rerankerConfig.getBaseUrl();
    if (rerankerConfig.isEnabled() && baseUrl != null && !baseUrl.isBlank()) {
      log.info(
          "ClusterConfig: TEI reranker enabled — {}, minScore={}",
          baseUrl,
          rerankerConfig.getMinScore());
      return new TeiScoringModel(baseUrl);
    }
    return null;
  }

  private ContentRetriever buildRetriever(
      final QdrantClient qdrantClient,
      final AllMiniLmL6V2EmbeddingModel embeddingModel,
      final int maxResults,
      final double minScore,
      final TeiScoringModel scoringModel) {
    return new QdrantDirectRetriever(
        qdrantClient,
        embeddingModel,
        qdrantConfig.getCollection(),
        maxResults,
        (float) minScore,
        scoringModel,
        rerankerConfig.getMinScore(),
        rerankerConfig.getMaxSurvivors());
  }

  /**
   * Direct Qdrant retriever that explicitly requests vectors back (withVectors=true).
   * QdrantEmbeddingStore.search() omits this flag, causing CosineSimilarity to fail with "vector
   * length 0" when Qdrant returns points without embedded vectors.
   */
  private static class QdrantDirectRetriever implements ContentRetriever {
    private static final String PAYLOAD_TEXT_KEY = "text_segment";
    private final QdrantClient qdrantClient;
    private final AllMiniLmL6V2EmbeddingModel embeddingModel;
    private final String collectionName;
    private final int maxResults;
    private final float minScore;
    private final TeiScoringModel scoringModel;
    private final double rerankerMinScore;
    private final int maxSurvivors;

    QdrantDirectRetriever(
        final QdrantClient qdrantClient,
        final AllMiniLmL6V2EmbeddingModel embeddingModel,
        final String collectionName,
        final int maxResults,
        final float minScore,
        final TeiScoringModel scoringModel,
        final double rerankerMinScore,
        final int maxSurvivors) {
      this.qdrantClient = qdrantClient;
      this.embeddingModel = embeddingModel;
      this.collectionName = collectionName;
      this.maxResults = maxResults;
      this.minScore = minScore;
      this.scoringModel = scoringModel;
      this.rerankerMinScore = rerankerMinScore;
      this.maxSurvivors = maxSurvivors;
    }

    /**
     * The text to search with: what the router passed as {@link FollowUp#SEARCH_TEXT} (a follow-up
     * or continuation joined to its previous question), else the query itself — joined to the
     * previous question when it is a pronoun follow-up, using the session messages in the query
     * metadata.
     */
    static String searchText(final Query query) {
      final dev.langchain4j.rag.query.Metadata meta = query.metadata();
      if (meta == null) return query.text();
      final dev.langchain4j.invocation.InvocationParameters params = meta.invocationParameters();
      final Object routed = params == null ? null : params.get(FollowUp.SEARCH_TEXT);
      if (routed instanceof String text && !text.isBlank()) return text;
      return FollowUp.isFollowUp(query.text())
          ? FollowUp.withPreviousExchange(query.text(), meta.chatMemory())
          : query.text();
    }

    @Override
    public List<Content> retrieve(final Query query) {
      try {
        final String searchText = searchText(query);
        float[] vector = embeddingModel.embed(searchText).content().vector();
        log.info(
            "Qdrant retrieval: querying '{}' minScore={} maxResults={}",
            collectionName,
            minScore,
            maxResults);

        List<Float> vectorList = new ArrayList<>(vector.length);
        for (float v : vector) vectorList.add(v);

        SearchPoints request =
            SearchPoints.newBuilder()
                .setCollectionName(collectionName)
                .addAllVector(vectorList)
                .setLimit(maxResults)
                .setScoreThreshold(minScore)
                .setWithPayload(WithPayloadSelector.newBuilder().setEnable(true).build())
                .setWithVectors(WithVectorsSelector.newBuilder().setEnable(true).build())
                .build();

        List<ScoredPoint> points = qdrantClient.searchAsync(request).get();
        log.info(
            "Qdrant retrieval: got {} results — scores: {}",
            points.size(),
            points.stream().map(p -> String.format("%.4f", p.getScore())).toList());

        List<Content> contents = new ArrayList<>();
        for (ScoredPoint point : points) {
          Map<String, io.qdrant.client.grpc.JsonWithInt.Value> payload = point.getPayloadMap();
          io.qdrant.client.grpc.JsonWithInt.Value textValue = payload.get(PAYLOAD_TEXT_KEY);
          if (textValue == null) continue;
          // LangChain4j stores text_segment as a JSON struct {"text": "...", "metadata": {...}}
          String text =
              textValue.hasStructValue()
                  ? textValue
                      .getStructValue()
                      .getFieldsOrDefault(
                          "text", io.qdrant.client.grpc.JsonWithInt.Value.getDefaultInstance())
                      .getStringValue()
                  : textValue.getStringValue();
          Metadata metadata = new Metadata();
          payload.forEach(
              (k, v) -> {
                if (!PAYLOAD_TEXT_KEY.equals(k)) metadata.put(k, v.getStringValue());
              });
          contents.add(Content.from(TextSegment.from(text, metadata)));
        }
        return applyReranking(contents, searchText);
      } catch (Exception e) {
        log.warn(
            "Qdrant retrieval failed for collection '{}' — proceeding without context",
            collectionName,
            e);
        return Collections.emptyList();
      }
    }

    List<Content> applyReranking(final List<Content> contents, final String queryText) {
      if (scoringModel == null || contents.isEmpty()) {
        return contents;
      }
      List<TextSegment> segments = contents.stream().map(Content::textSegment).toList();
      List<Double> scores = scoringModel.scoreAll(segments, queryText);
      record Scored(Content content, double score) {}
      List<Scored> filtered = new ArrayList<>();
      for (int i = 0; i < contents.size(); i++) {
        if (scores.get(i) >= rerankerMinScore) {
          filtered.add(new Scored(contents.get(i), scores.get(i)));
        }
      }
      filtered.sort((a, b) -> Double.compare(b.score(), a.score()));
      if (maxSurvivors > 0 && filtered.size() > maxSurvivors) {
        filtered = filtered.subList(0, maxSurvivors);
      }
      log.info(
          "Reranker: {}/{} chunks survived minScore={} (cap={})",
          filtered.size(),
          contents.size(),
          rerankerMinScore,
          maxSurvivors > 0 ? maxSurvivors : "none");
      return filtered.stream().map(Scored::content).toList();
    }
  }

  /**
   * Parses a duration string in the form {@code "Ns"} (e.g. {@code "60s"}) into a {@link Duration}.
   * Falls back to 60 seconds on parse failure.
   */
  private Duration parseDuration(final String value) {
    Duration result = Duration.ofSeconds(60);
    if (value != null && value.endsWith("s")) {
      try {
        result = Duration.ofSeconds(Long.parseLong(value.substring(0, value.length() - 1)));
      } catch (NumberFormatException ignored) {
        // return default
      }
    }
    return result;
  }
}
