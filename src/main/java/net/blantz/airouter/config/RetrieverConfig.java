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
 * Spring {@code @ConfigurationProperties} binding for all {@code retriever.*} entries in {@code
 * application.properties}.
 *
 * <p>Each nested static class maps to one agent's Qdrant retrieval thresholds.
 */
@Configuration
@ConfigurationProperties(prefix = "retriever")
public class RetrieverConfig {

  /** Creates the config; Spring populates its fields via {@code retriever.*} property binding. */
  public RetrieverConfig() {}

  @Getter @Setter private Planner planner = new Planner();
  @Getter @Setter private Coder coder = new Coder();
  @Getter @Setter private RagSettings rag = new RagSettings();
  @Getter @Setter private General general = new General();

  /** Retrieval settings for {@code PlannerAgent}. */
  @Getter
  @Setter
  public static class Planner {

    /** Creates the settings; Spring populates its fields via {@code retriever.planner.*}. */
    public Planner() {}

    private int maxResults = 5;
    private double minScore = 0.72;

    /**
     * Probe gate (Ai-router#23): when the best Qdrant score is below this, nothing is retrieved and
     * the reranker isn't asked; {@code 0} turns it off.
     */
    private double gateMinScore = 0.5;
  }

  /** Retrieval settings for {@code CoderAgent}. */
  @Getter
  @Setter
  public static class Coder {

    /** Creates the settings; Spring populates its fields via {@code retriever.coder.*}. */
    public Coder() {}

    private int maxResults = 5;
    private double minScore = 0.40;
  }

  /** Retrieval settings for {@code RagAgent}. */
  @Getter
  @Setter
  public static class RagSettings {

    /** Creates the settings; Spring populates its fields via {@code retriever.rag.*}. */
    public RagSettings() {}

    private int maxResults = 8;
    private double minScore = 0.65;
  }

  /** Retrieval settings for the general-purpose ({@code StrongAgent}) retriever. */
  @Getter
  @Setter
  public static class General {

    /** Creates the settings; Spring populates its fields via {@code retriever.general.*}. */
    public General() {}

    private int maxResults = 5;
    private double minScore = 0.45;

    /**
     * Probe gate (Ai-router#23): when the best Qdrant score is below this, nothing is retrieved and
     * the reranker isn't asked; {@code 0} turns it off.
     */
    private double gateMinScore = 0.5;
  }
}
