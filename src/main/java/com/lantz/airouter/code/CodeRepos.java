package com.lantz.airouter.code;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.stereotype.Component;

/**
 * Finds the git repos under {@code cluster.code-search.roots} and keeps each one's knowledge graph,
 * re-reading a graph only when its file changes.
 */
@Component
@ConditionalOnBooleanProperty(name = "cluster.code-search.enabled", matchIfMissing = true)
public class CodeRepos {

  private static final String GRAPH = ".ua/knowledge-graph.json";

  private final CodeSearchProperties properties;
  private final Map<Path, CachedGraph> graphs = new ConcurrentHashMap<>();

  private record CachedGraph(long modified, CodeGraph graph) {}

  /**
   * Creates the finder.
   *
   * @param properties supplies the roots
   */
  public CodeRepos(final CodeSearchProperties properties) {
    this.properties = properties;
  }

  /**
   * Returns the repos to index, by name (the folder name), in root order. A root that is itself a
   * repo is one repo; otherwise each child folder holding a {@code .git} is.
   *
   * @return repo name to folder
   */
  public Map<String, Path> repos() {
    final Map<String, Path> repos = new LinkedHashMap<>();
    for (final String root : properties.getRoots()) {
      final Path dir = Path.of(root.strip());
      if (isRepo(dir)) {
        repos.putIfAbsent(dir.getFileName().toString(), dir);
        continue;
      }
      if (!Files.isDirectory(dir)) continue;
      try (Stream<Path> children = Files.list(dir)) {
        children
            .filter(CodeRepos::isRepo)
            .sorted()
            .forEach(child -> repos.putIfAbsent(child.getFileName().toString(), child));
      } catch (IOException e) {
        // an unreadable root contributes no repos
      }
    }
    return repos;
  }

  private static boolean isRepo(final Path dir) {
    return Files.isDirectory(dir) && Files.exists(dir.resolve(".git"));
  }

  /**
   * Returns a repo's knowledge graph, or {@link CodeGraph#EMPTY} when it has none.
   *
   * @param repo the repo's folder
   * @return its graph
   */
  public CodeGraph graph(final Path repo) {
    final Path file = repo.resolve(GRAPH);
    long modified;
    try {
      modified = Files.getLastModifiedTime(file).toMillis();
    } catch (IOException e) {
      graphs.remove(repo);
      return CodeGraph.EMPTY;
    }
    final CachedGraph cached = graphs.get(repo);
    if (cached != null && cached.modified() == modified) return cached.graph();
    final CodeGraph graph = CodeGraph.load(file);
    graphs.put(repo, new CachedGraph(modified, graph));
    return graph;
  }

  /**
   * Returns a repo's graph by name.
   *
   * @param name the repo's name
   * @return its graph, or {@link CodeGraph#EMPTY} for an unknown repo
   */
  public CodeGraph graph(final String name) {
    final Path repo = repos().get(name);
    return repo == null ? CodeGraph.EMPTY : graph(repo);
  }
}
