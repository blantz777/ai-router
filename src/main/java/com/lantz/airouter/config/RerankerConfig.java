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

  /** Base URL of the TEI reranker service (e.g. {@code http://10.0.1.252:8090}). */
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
}
