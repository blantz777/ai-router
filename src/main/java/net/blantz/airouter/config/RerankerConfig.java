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
package net.blantz.airouter.config;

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
