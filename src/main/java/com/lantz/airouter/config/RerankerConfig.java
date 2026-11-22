package com.lantz.airouter.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * Spring {@code @ConfigurationProperties} binding for all {@code cluster.reranker.*} entries in
 * {@code application.properties}.
 *
 * <p>Controls the TEI cross-encoder reranking stage that filters bi-encoder candidates from Qdrant.
 */
@Configuration
@ConfigurationProperties(prefix = "cluster.reranker")
public class RerankerConfig {

  /**
   * Creates the config; Spring populates its fields via {@code cluster.reranker.*} property
   * binding.
   */
  public RerankerConfig() {}

  /** Base URL of the TEI reranker service ({@code cluster.reranker.url}). */
  @Getter @Setter private String baseUrl = "";

  /** Minimum reranker score; chunks below this threshold are dropped before the agent sees them. */
  @Getter @Setter private double minScore = 0.5;

  /**
   * Maximum chunks passed to the LLM after reranking, sorted by score descending. Caps context size
   * when many chunks exceed minScore (e.g. topic-rich collections). Set to 0 to pass all survivors.
   */
  @Getter @Setter private int maxSurvivors = 5;

  /**
   * Whether reranking is active. Set to {@code false} to bypass the cross-encoder without a code
   * change.
   */
  @Getter @Setter private boolean enabled;

  /**
   * How long one rerank call may take before the retrieval goes on without it (Ai-router#12): the
   * chunks then keep Qdrant's order.
   */
  @Getter @Setter private java.time.Duration timeout = java.time.Duration.ofSeconds(10);
}
