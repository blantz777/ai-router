/*
 * Copyright (C) 2026 Brian Lantz
 *
 * This program is free software: you can redistribute it and/or modify it under
 * the terms of the GNU General Public License as published by the Free Software
 * Foundation, either version 3 of the License, or (at your option) any later
 * version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY
 * WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A
 * PARTICULAR PURPOSE. See the GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License along with
 * this program. If not, see <https://www.gnu.org/licenses/>.
 */
package net.blantz.airouter.wiring;

import dev.langchain4j.model.embedding.onnx.allminilml6v2.AllMiniLmL6V2EmbeddingModel;
import dev.langchain4j.rag.content.Content;
import dev.langchain4j.rag.content.retriever.ContentRetriever;
import io.qdrant.client.QdrantClient;
import io.qdrant.client.QdrantGrpcClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import net.blantz.airouter.code.CodeContextRetriever;
import net.blantz.airouter.config.QdrantConfig;
import net.blantz.airouter.config.RerankerConfig;
import net.blantz.airouter.config.RetrieverConfig;
import net.blantz.airouter.rag.QdrantDirectRetriever;
import net.blantz.airouter.rag.RagSources;
import net.blantz.airouter.rag.TeiScoringModel;
import net.blantz.rag.RagModels;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The knowledge-base beans (Ai-router#25, out of {@link ClusterConfig}): the embedding model, the
 * Qdrant client and each agent's retriever ({@link QdrantDirectRetriever} over {@code
 * documents_v2}, with the reranker and, for the planner and brainiac, the probe gate; the coder's
 * is code search only).
 */
@Configuration
public class RagBeans {

  private static final Logger log = LoggerFactory.getLogger(RagBeans.class);

  private final QdrantConfig qdrantConfig;
  private final RerankerConfig rerankerConfig;
  private final RetrieverConfig retrieverConfig;
  private final net.blantz.airouter.rag.@Nullable RagScope ragScope;

  /**
   * Creates the knowledge-base beans' configuration.
   *
   * @param qdrantConfig {@code cluster.qdrant.*}
   * @param rerankerConfig {@code cluster.reranker.*}
   * @param retrieverConfig {@code retriever.*}
   * @param ragScope the sources a request limits the knowledge base to (absent in some tests)
   */
  public RagBeans(
      final QdrantConfig qdrantConfig,
      final RerankerConfig rerankerConfig,
      final RetrieverConfig retrieverConfig,
      final ObjectProvider<net.blantz.airouter.rag.RagScope> ragScope) {
    this.qdrantConfig = qdrantConfig;
    this.rerankerConfig = rerankerConfig;
    this.retrieverConfig = retrieverConfig;
    this.ragScope = ragScope == null ? null : ragScope.getIfAvailable();
  }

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
    AllMiniLmL6V2EmbeddingModel model = RagModels.embeddingModel();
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
   * Planner retriever — {@code retriever.planner.max-results} / {@code .min-score}.
   *
   * @param qdrantClient the shared Qdrant client
   * @param embeddingModel the embedding model used to vectorise the query when retrieving planner
   *     context
   * @param codeContext the code-search retriever, when code search is enabled: its matches follow
   *     the documents
   * @return the planner {@link ContentRetriever} bean
   */
  @Bean
  public ContentRetriever plannerRetriever(
      final QdrantClient qdrantClient,
      final AllMiniLmL6V2EmbeddingModel embeddingModel,
      final ObjectProvider<CodeContextRetriever> codeContext) {
    final ContentRetriever documents =
        buildRetriever(
            qdrantClient,
            embeddingModel,
            retrieverConfig.getPlanner().getMaxResults(),
            retrieverConfig.getPlanner().getMinScore(),
            retrieverConfig.getPlanner().getGateMinScore(),
            scoringModel());
    final CodeContextRetriever code = codeContext.getIfAvailable();
    if (code == null) return documents;
    // Documents first, then the user's own code that matches (none when nothing scores high).
    return query -> {
      final List<Content> found = new ArrayList<>(documents.retrieve(query));
      found.addAll(code.retrieve(query));
      return found;
    };
  }

  /**
   * Coder retriever: the user's own code that matches the request ({@code
   * cluster.code-search.context.*}); nothing when code search is off. Knowledge-base documents are
   * left out on purpose: the coder works from the specification and the code.
   *
   * @param codeContext the code-search retriever, when code search is enabled
   * @return the coder {@link ContentRetriever} bean
   */
  @Bean
  public ContentRetriever coderRetriever(final ObjectProvider<CodeContextRetriever> codeContext) {
    final CodeContextRetriever code = codeContext.getIfAvailable();
    // A wrapper, not the bean itself: Spring would otherwise see two CodeContextRetriever beans.
    return code != null ? code::retrieve : query -> List.of();
  }

  /**
   * RAG retriever — {@code retriever.rag.max-results} / {@code .min-score}.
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
            0,
            scoringModel());
    // With no chunks LangChain4j injects nothing, and the 4B model answered from memory — e.g.
    // "Baeldung covers lifecycle annotations such as @New and @Inserted", which don't exist.
    // Telling it explicitly lets RagAgent's "say so if it isn't in the documents" rule apply.
    return query -> {
      final List<Content> found = retriever.retrieve(query);
      return found.isEmpty() ? List.of(Content.from(RagSources.NO_MATCHING_DOCUMENTS)) : found;
    };
  }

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
        "ClusterConfig: generalRetriever created minScore={} gate={} maxResults={}",
        retrieverConfig.getGeneral().getMinScore(),
        retrieverConfig.getGeneral().getGateMinScore(),
        retrieverConfig.getGeneral().getMaxResults());
    return buildRetriever(
        qdrantClient,
        embeddingModel,
        retrieverConfig.getGeneral().getMaxResults(),
        retrieverConfig.getGeneral().getMinScore(),
        retrieverConfig.getGeneral().getGateMinScore(),
        scoringModel());
  }

  /**
   * The reranker client, built once and shared by every retriever (Ai-router#25: it was built per
   * retriever), or {@code null} when reranking is off.
   *
   * @return the client, or {@code null}
   */
  @Nullable TeiScoringModel scoringModel() {
    return scoring
        .updateAndGet(
            held -> held != null ? held : java.util.Optional.ofNullable(buildScoringModel()))
        .orElse(null);
  }

  private final java.util.concurrent.atomic.AtomicReference<java.util.Optional<TeiScoringModel>>
      scoring = new java.util.concurrent.atomic.AtomicReference<>();

  /** Returns a {@link TeiScoringModel} when reranking is enabled, or {@code null} otherwise. */
  private @Nullable TeiScoringModel buildScoringModel() {
    final String baseUrl = rerankerConfig.getBaseUrl();
    if (rerankerConfig.isEnabled() && baseUrl != null && !baseUrl.isBlank()) {
      log.info(
          "ClusterConfig: TEI reranker enabled — {}, minScore={}",
          baseUrl,
          rerankerConfig.getMinScore());
      return new TeiScoringModel(baseUrl, rerankerConfig.getTimeout());
    }
    return null;
  }

  private ContentRetriever buildRetriever(
      final QdrantClient qdrantClient,
      final AllMiniLmL6V2EmbeddingModel embeddingModel,
      final int maxResults,
      final double minScore,
      final double gateMinScore,
      final @Nullable TeiScoringModel scoringModel) {
    return new QdrantDirectRetriever(
        qdrantClient,
        embeddingModel,
        qdrantConfig.getCollection(),
        maxResults,
        (float) minScore,
        scoringModel,
        rerankerConfig.getMinScore(),
        rerankerConfig.getMaxSurvivors(),
        gateMinScore,
        memoryId -> ragScope == null ? Set.of() : ragScope.sourcesFor(memoryId));
  }
}
