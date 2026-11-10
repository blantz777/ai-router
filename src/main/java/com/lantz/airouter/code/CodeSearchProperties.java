package com.lantz.airouter.code;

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

    /** Lowest vector score added: high, so unrelated prompts get no code at all. */
    private double minScore = 0.45;
  }
}
