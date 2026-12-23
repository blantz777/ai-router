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
 * Finds the git repos under {@code cluster.code-search.roots} and keeps each one's graph, by {@code
 * cluster.code-search.graph}: {@code local} (the default) builds it from the files each index run
 * reads ({@link LocalGraph}); {@code ua} reads the {@code /understand} knowledge graph, re-reading
 * it only when its file changes; {@code none} uses none.
 */
@Component
@ConditionalOnBooleanProperty(name = "cluster.code-search.enabled", matchIfMissing = true)
public class CodeRepos {

  private static final String GRAPH = ".ua/knowledge-graph.json";
  private static final String LOCAL = "local";
  private static final String UA = "ua";

  private final CodeSearchProperties properties;
  private final Map<Path, CachedGraph> graphs = new ConcurrentHashMap<>();
  private final Map<Path, CodeGraph> localGraphs = new ConcurrentHashMap<>();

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
   * Returns a repo's graph for an index run, given the files it read: in {@code local} mode built
   * from them (and kept for searches), otherwise {@link #graph(Path)}.
   *
   * @param repo the repo's folder
   * @param texts each indexed file's text, by repo-relative path
   * @return its graph
   */
  public CodeGraph graph(final Path repo, final Map<String, String> texts) {
    if (!LOCAL.equals(mode())) return graph(repo);
    final CodeGraph graph = LocalGraph.build(texts);
    localGraphs.put(repo, graph);
    return graph;
  }

  private String mode() {
    final String mode = properties.getGraph();
    return mode == null ? LOCAL : mode.strip().toLowerCase(java.util.Locale.ROOT);
  }

  /**
   * Returns a repo's graph: in {@code local} mode the one its last index run built ({@link
   * CodeGraph#EMPTY} before that), in {@code ua} mode its knowledge graph, else {@link
   * CodeGraph#EMPTY}.
   *
   * @param repo the repo's folder
   * @return its graph
   */
  public CodeGraph graph(final Path repo) {
    return switch (mode()) {
      case LOCAL -> localGraphs.getOrDefault(repo, CodeGraph.EMPTY);
      case UA -> understandGraph(repo);
      default -> CodeGraph.EMPTY;
    };
  }

  private CodeGraph understandGraph(final Path repo) {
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
