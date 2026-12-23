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
package net.blantz.airouter.code;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * {@code cluster.code-search.*}: what code is indexed, where, how often, and how it is searched.
 */
@Configuration
@ConfigurationProperties(prefix = "cluster.code-search")
@Getter
@Setter
public class CodeSearchProperties {

  /** Creates the settings; Spring fills them from {@code cluster.code-search.*}. */
  public CodeSearchProperties() {}

  /** Folders to index: a git repo itself, or a folder whose child folders are git repos. */
  private List<String> roots = new ArrayList<>();

  /** Qdrant collection holding the code chunks. */
  private String collection = "code_v1";

  /** Delay before the first index run after startup. */
  private Duration initialDelay = Duration.ofMinutes(2);

  /** Time between index runs (each only re-embeds files that changed). */
  private Duration sweepInterval = Duration.ofMinutes(10);

  /** Larger files are skipped (generated code, data). */
  private long maxFileBytes = 256 * 1024;

  /** Path segments never indexed (build output, dependencies, test fixtures). */
  private List<String> excludeDirs = new ArrayList<>();

  /** Chunks embedded per call to the embedding model. */
  private int embedBatch = 64;

  /** Search defaults for the {@code search_code} tool and {@code /api/code/search}. */
  private Search search = new Search();

  /** The embedding model: the reranker service's {@code /embed}, or the router's MiniLM. */
  private Embedder embedder = new Embedder();

  /**
   * Where each file's summary, layer and related files come from: {@code local} (built from the
   * repo's own doc comments, packages and imports on every index run, no model; cluster-build#26),
   * {@code ua} (the {@code /understand} knowledge graph in {@code .ua/}) or {@code none}. Summaries
   * are embedded, so changing it needs another collection, or re-embeds everything.
   */
  private String graph = "local";

  /** Keyword search (BM25 over identifiers), fused with the vector search. */
  private Keyword keyword = new Keyword();

  /**
   * Candidates the reranker reorders: each search lane fetches this many, and the fused list's
   * first this many are reranked (cluster-build#26 step 1 reranked the top 30).
   */
  private int rerankCandidates = 30;

  /**
   * Markdown hits kept in place; the rest move behind every other hit, so docs (whose sentences the
   * keyword search matches word for word) don't push the code out (cluster-build#26). Negative: no
   * cap.
   */
  private int maxDocHits = 2;

  /** {@code cluster.code-search.embedder.*}. */
  @Getter
  @Setter
  public static class Embedder {

    /** Creates the settings. */
    public Embedder() {}

    /**
     * Base URL of a TEI-compatible {@code /embed} (the reranker service with {@code
     * --embed-model}); blank for the router's in-process MiniLM. Changing the model needs another
     * collection: the vectors of one model mean nothing to another.
     */
    private String url = "";

    /** Prepended to a question before it is embedded (Qwen3-Embedding's instruction). */
    private String queryPrefix = "";

    /** How long one call to {@code /embed} may take (an index batch embeds many chunks). */
    private Duration timeout = Duration.ofSeconds(60);
  }

  /** {@code cluster.code-search.keyword.*}. */
  @Getter
  @Setter
  public static class Keyword {

    /** Creates the settings. */
    public Keyword() {}

    /** Whether keyword search runs beside the vector search. */
    private boolean enabled = true;
  }

  /** Code given to the planner and coder agents as context. */
  private Context context = new Context();

  /** {@code cluster.code-search.search.*}. */
  @Getter
  @Setter
  public static class Search {

    /** Creates the settings. */
    public Search() {}

    /** Results returned when the caller names no limit. */
    private int maxResults = 8;

    /** Lowest vector score returned. */
    private double minScore = 0.2;
  }

  /** {@code cluster.code-search.context.*}. */
  @Getter
  @Setter
  public static class Context {

    /** Creates the settings. */
    public Context() {}

    /** Whether the planner and coder agents get matching code as context. */
    private boolean enabled = true;

    /** Most chunks added to a prompt. */
    private int maxResults = 4;

    /**
     * Lowest vector score added when the reranker didn't score the hits: high, so unrelated prompts
     * get no code at all. Only vector hits pass it.
     */
    private double minScore = 0.45;

    /**
     * Lowest reranker score added when the reranker scored the hits (off-topic prompts score
     * ~0.04).
     */
    private double minRerankScore = 0.2;
  }
}
