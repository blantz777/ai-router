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
package net.blantz.airouter.reference;

import java.time.Duration;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * {@code cluster.reference-search.*}: how the {@code search_reference} tool and {@code
 * /api/reference/search} read a declared collection (ingest-watcher#12). What the collection
 * <em>is</em> (its version, model and vector size) is not here: that is its declaration in the
 * cluster file, {@code cluster.rag.collections.<collection>.*}, the lines ingest-watcher writes by.
 */
@Configuration
@ConfigurationProperties(prefix = "cluster.reference-search")
@Getter
@Setter
public class ReferenceSearchProperties {

  /** Creates the settings; Spring fills them from {@code cluster.reference-search.*}. */
  public ReferenceSearchProperties() {}

  /** The declared collection searched, by its plain name (its alias in Qdrant). */
  private String collection = "reference";

  /** Passages returned when a caller names no limit. */
  private int maxResults = 5;

  /** Passages fetched from Qdrant for the reranker to order. */
  private int candidates = 20;

  /** Least vector score of a candidate. */
  private float minScore;

  /** {@code cluster.reference-search.embedder.*}. */
  private Embedder embedder = new Embedder();

  /** Where and how a question is embedded. */
  @Getter
  @Setter
  public static class Embedder {

    /** Creates the settings. */
    public Embedder() {}

    /**
     * Base URL of the TEI-compatible {@code /embed} that serves the collection's model (the
     * reranker service); blank leaves the search unavailable.
     */
    private String url = "";

    /**
     * Put before a question before it is embedded: the collection's model's query instruction
     * (Qwen3's {@code Instruct: ...\nQuery: }). Never put before a document.
     */
    private String queryPrefix = "";

    /** How long one call to {@code /embed} may take. */
    private Duration timeout = Duration.ofSeconds(30);
  }
}
