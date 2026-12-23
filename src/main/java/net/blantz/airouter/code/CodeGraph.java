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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What a repo's {@code .ua/knowledge-graph.json} (written by the {@code /understand} skill) says
 * about its files: a summary per file and per class or function, the architectural layer, and the
 * files each one imports, is used by and is tested by.
 *
 * <p>The graph is advisory: it may be older than the code (its line ranges then point slightly
 * off), and a repo without one simply gets no summaries. A graph that cannot be read is treated as
 * absent.
 */
public final class CodeGraph {

  /** A graph with nothing in it, for a repo that has none. */
  public static final CodeGraph EMPTY = new CodeGraph("", Map.of(), Map.of());

  private static final ObjectMapper MAPPER = new ObjectMapper();

  /** Edge types that mean "the source file uses the target file". */
  private static final Set<String> USES = Set.of("imports", "depends_on", "calls", "implements");

  /**
   * The graph's view of one file.
   *
   * @param summary what the file does, or empty
   * @param layer the architectural layer's name, or empty
   * @param uses files this one imports or calls (repo-relative paths)
   * @param usedBy files that import or call this one
   * @param testedBy test files for this one
   */
  public record FileInfo(
      String summary, String layer, List<String> uses, List<String> usedBy, List<String> testedBy) {

    static final FileInfo NONE = new FileInfo("", "", List.of(), List.of(), List.of());
  }

  /**
   * A class or function the graph describes.
   *
   * @param start first line
   * @param end last line
   * @param summary what it does
   */
  record Symbol(int start, int end, String summary) {}

  private final String version;
  private final Map<String, FileInfo> files;
  private final Map<String, List<Symbol>> symbols;
  private final boolean local;

  private CodeGraph(
      final String version,
      final Map<String, FileInfo> files,
      final Map<String, List<Symbol>> symbols) {
    this(version, files, symbols, false);
  }

  private CodeGraph(
      final String version,
      final Map<String, FileInfo> files,
      final Map<String, List<Symbol>> symbols,
      final boolean local) {
    this.version = version;
    this.files = files;
    this.symbols = symbols;
    this.local = local;
  }

  /**
   * A graph built from the repo's own files ({@link LocalGraph}): file summaries only, no symbols.
   *
   * @param files each file's info
   * @return the graph
   */
  static CodeGraph local(final Map<String, FileInfo> files) {
    return new CodeGraph("local", Map.copyOf(files), Map.of(), true);
  }

  /**
   * What a file's embedded text depends on besides its own content: the file's summary for a local
   * graph, which changes only when that file's doc comment does; the whole graph's {@link
   * #version()} for a {@code /understand} graph.
   *
   * @param path repo-relative path
   * @return a key that changes when the file's chunks must be re-embedded
   */
  public String embedKey(final String path) {
    return local ? "local\0" + file(path).summary() : version;
  }

  /**
   * Reads a graph file; a missing or unreadable one gives {@link #EMPTY}.
   *
   * @param graphFile path of {@code knowledge-graph.json}
   * @return the graph
   */
  public static CodeGraph load(final Path graphFile) {
    if (!Files.isRegularFile(graphFile)) return EMPTY;
    try {
      return parse(MAPPER.readTree(graphFile.toFile()));
    } catch (IOException | RuntimeException e) {
      return EMPTY;
    }
  }

  /**
   * Builds a graph from its parsed JSON.
   *
   * @param root the graph document
   * @return the graph
   */
  static CodeGraph parse(final JsonNode root) {
    final Map<String, String> nodeFile = new HashMap<>();
    final Map<String, String> fileSummary = new HashMap<>();
    final Map<String, List<Symbol>> symbols = new HashMap<>();
    for (final JsonNode node : root.path("nodes")) {
      final String path = node.path("filePath").asText("");
      if (path.isEmpty()) continue;
      nodeFile.put(node.path("id").asText(), path);
      final String summary = node.path("summary").asText("");
      final JsonNode range = node.path("lineRange");
      if ("file".equals(node.path("type").asText())) {
        fileSummary.put(path, summary);
      } else if (range.size() == 2 && !summary.isEmpty()) {
        symbols
            .computeIfAbsent(path, p -> new ArrayList<>())
            .add(new Symbol(range.get(0).asInt(), range.get(1).asInt(), summary));
      }
    }
    final Map<String, String> layers = new HashMap<>();
    for (final JsonNode layer : root.path("layers")) {
      for (final JsonNode id : layer.path("nodeIds")) {
        final String path = nodeFile.get(id.asText());
        if (path != null) layers.putIfAbsent(path, layer.path("name").asText(""));
      }
    }
    final Map<String, Set<String>> uses = new HashMap<>();
    final Map<String, Set<String>> usedBy = new HashMap<>();
    final Map<String, Set<String>> testedBy = new HashMap<>();
    for (final JsonNode edge : root.path("edges")) {
      final String from = nodeFile.get(edge.path("source").asText());
      final String to = nodeFile.get(edge.path("target").asText());
      if (from == null || to == null || from.equals(to)) continue;
      final String type = edge.path("type").asText();
      if (USES.contains(type)) {
        uses.computeIfAbsent(from, k -> new LinkedHashSet<>()).add(to);
        usedBy.computeIfAbsent(to, k -> new LinkedHashSet<>()).add(from);
      } else if ("tested_by".equals(type)) {
        testedBy.computeIfAbsent(from, k -> new LinkedHashSet<>()).add(to);
      }
    }
    final Set<String> paths = new LinkedHashSet<>(fileSummary.keySet());
    paths.addAll(layers.keySet());
    paths.addAll(uses.keySet());
    paths.addAll(usedBy.keySet());
    final Map<String, FileInfo> files = new HashMap<>();
    for (final String path : paths) {
      files.put(
          path,
          new FileInfo(
              fileSummary.getOrDefault(path, ""),
              layers.getOrDefault(path, ""),
              List.copyOf(uses.getOrDefault(path, Set.of())),
              List.copyOf(usedBy.getOrDefault(path, Set.of())),
              List.copyOf(testedBy.getOrDefault(path, Set.of()))));
    }
    final JsonNode project = root.path("project");
    final String version =
        project.path("gitCommitHash").asText("") + "@" + project.path("analyzedAt").asText("");
    return new CodeGraph(version, files, symbols);
  }

  /**
   * Identifies this version of the graph, so chunks embedded with older summaries are re-embedded
   * when the graph is regenerated.
   *
   * @return a version string; empty for {@link #EMPTY}
   */
  public String version() {
    return version;
  }

  /**
   * Returns what the graph knows about a file.
   *
   * @param path repo-relative path
   * @return the file's info; all-empty when the graph does not know it
   */
  public FileInfo file(final String path) {
    return files.getOrDefault(path, FileInfo.NONE);
  }

  /**
   * Returns the best summary for lines {@code start..end} of a file: the smallest described class
   * or function that overlaps them most, else the file's summary.
   *
   * @param path repo-relative path
   * @param start first line
   * @param end last line
   * @return a summary, or empty when the graph has none
   */
  public String summary(final String path, final int start, final int end) {
    Symbol best = null;
    int bestOverlap = 0;
    for (final Symbol symbol : symbols.getOrDefault(path, List.of())) {
      final int overlap = Math.min(end, symbol.end()) - Math.max(start, symbol.start()) + 1;
      final boolean better =
          overlap > bestOverlap
              || overlap == bestOverlap
                  && best != null
                  && symbol.end() - symbol.start() < best.end() - best.start();
      if (overlap > 0 && better) {
        best = symbol;
        bestOverlap = overlap;
      }
    }
    return best != null ? best.summary() : file(path).summary();
  }
}
