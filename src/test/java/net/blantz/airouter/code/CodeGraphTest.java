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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@DisplayName("CodeGraph")
class CodeGraphTest {

  static final String GRAPH =
      """
      {"project": {"gitCommitHash": "abc", "analyzedAt": "2026-11-01"},
       "nodes": [
         {"id": "file:A.java", "type": "file", "filePath": "A.java", "summary": "File A."},
         {"id": "class:A.java:A", "type": "class", "filePath": "A.java", "lineRange": [1, 40],
          "summary": "Class A."},
         {"id": "function:A.java:run", "type": "function", "filePath": "A.java",
          "lineRange": [10, 20], "summary": "Runs A."},
         {"id": "function:A.java:nosum", "type": "function", "filePath": "A.java",
          "lineRange": [12, 14]},
         {"id": "file:B.java", "type": "file", "filePath": "B.java", "summary": "File B."},
         {"id": "file:ATest.java", "type": "file", "filePath": "ATest.java", "summary": "Tests."},
         {"id": "document:README.md", "type": "document"}
       ],
       "edges": [
         {"source": "file:A.java", "target": "class:A.java:A", "type": "contains"},
         {"source": "function:A.java:run", "target": "file:B.java", "type": "calls"},
         {"source": "file:B.java", "target": "file:A.java", "type": "imports"},
         {"source": "file:A.java", "target": "file:ATest.java", "type": "tested_by"},
         {"source": "file:A.java", "target": "file:missing", "type": "imports"},
         {"source": "file:A.java", "target": "file:B.java", "type": "related"}
       ],
       "layers": [
         {"name": "Core", "nodeIds": ["file:A.java", "file:B.java", "nope"]},
         {"name": "Other", "nodeIds": ["file:A.java"]}
       ]}
      """;

  private static CodeGraph parse(final String json) throws Exception {
    return CodeGraph.parse(new ObjectMapper().readTree(json));
  }

  private static CodeGraph graph() throws Exception {
    return parse(GRAPH);
  }

  /** A graph of one file, A.java, holding the given described functions. */
  private static CodeGraph ofSymbols(final String... nodes) throws Exception {
    return parse("{\"nodes\": [" + String.join(",", nodes) + "]}");
  }

  /** A function of A.java on the given lines whose summary is its id. */
  private static String symbol(final String id, final int start, final int end) {
    return "{\"id\": \""
        + id
        + "\", \"type\": \"function\", \"filePath\": \"A.java\", \"lineRange\": ["
        + start
        + ", "
        + end
        + "], \"summary\": \""
        + id
        + "\"}";
  }

  @Test
  @DisplayName(
      "file info: summary, first layer, uses, used by, tests; self and unknown edges skipped")
  void fileInfo() throws Exception {
    final CodeGraph.FileInfo a = graph().file("A.java");
    assertEquals("File A.", a.summary());
    assertEquals("Core", a.layer());
    assertEquals(List.of("B.java"), a.uses());
    assertEquals(List.of("B.java"), a.usedBy());
    assertEquals(List.of("ATest.java"), a.testedBy());
    assertEquals("", graph().file("ATest.java").layer());
    assertSame(CodeGraph.FileInfo.NONE, graph().file("Z.java"));
    assertEquals("abc@2026-11-01", graph().version());
    assertEquals(
        "abc@2026-11-01",
        graph().embedKey("A.java"),
        "an /understand graph's chunks are re-embedded when the graph is");
  }

  @Test
  @DisplayName("nodes without a path, unknown sources and same-file edges add nothing")
  void onlyEdgesBetweenTwoKnownFilesCount() throws Exception {
    final CodeGraph g =
        parse(
            """
            {"nodes": [
               {"id": "f:A", "type": "file", "filePath": "A.java", "summary": "A."},
               {"id": "fn:A", "type": "function", "filePath": "A.java", "summary": "run"},
               {"id": "f:B", "type": "file", "filePath": "B.java", "summary": "B."},
               {"id": "doc", "type": "document", "summary": "README"}
             ],
             "edges": [
               {"source": "doc", "target": "f:A", "type": "imports"},
               {"source": "unknown", "target": "f:A", "type": "imports"},
               {"source": "fn:A", "target": "f:A", "type": "calls"},
               {"source": "f:B", "target": "f:A", "type": "imports"}
             ],
             "layers": [{"name": "Core", "nodeIds": ["f:A", "unknown"]}]}
            """);
    assertEquals(List.of("B.java"), g.file("A.java").usedBy());
    assertEquals(List.of(), g.file("A.java").uses());
    assertEquals("Core", g.file("A.java").layer());
    assertSame(CodeGraph.FileInfo.NONE, g.file(null));
    assertSame(CodeGraph.FileInfo.NONE, g.file(""));
    assertEquals("A.", g.summary("A.java", 1, 5), "a symbol without a line range is no symbol");
  }

  @Test
  @DisplayName("summary: smallest overlapping symbol, else the file's, else empty")
  void summary() throws Exception {
    final CodeGraph g = graph();
    assertEquals("Runs A.", g.summary("A.java", 11, 19));
    assertEquals("Class A.", g.summary("A.java", 5, 25), "most overlap wins");
    assertEquals("Runs A.", g.summary("A.java", 12, 14), "equal overlap: the smaller symbol");
    assertEquals("Class A.", g.summary("A.java", 30, 35));
    assertEquals("File A.", g.summary("A.java", 50, 60));
    assertEquals("File B.", g.summary("B.java", 1, 5));
    assertEquals("", g.summary("C.java", 1, 5));
  }

  @Test
  @DisplayName("summary: one shared line is an overlap; the line after a symbol's end isn't")
  void aSingleSharedLineIsAnOverlap() throws Exception {
    final CodeGraph g = ofSymbols(symbol("big", 1, 40));
    assertEquals("big", g.summary("A.java", 40, 50));
    assertEquals("", g.summary("A.java", 41, 45));
  }

  @Test
  @DisplayName("summary: an equal overlap keeps the earlier symbol unless the later is smaller")
  void onAnEqualOverlapTheSmallerSymbolWins() throws Exception {
    final CodeGraph g =
        ofSymbols(symbol("outer", 1, 40), symbol("run", 10, 20), symbol("mid", 5, 30));
    assertEquals("run", g.summary("A.java", 12, 14));
    final CodeGraph same = ofSymbols(symbol("first", 1, 10), symbol("second", 11, 20));
    assertEquals("first", same.summary("A.java", 10, 11), "same size, same overlap");
    final CodeGraph smallFirst = ofSymbols(symbol("small", 5, 8), symbol("large", 1, 10));
    assertEquals("small", smallFirst.summary("A.java", 5, 8));
    final CodeGraph largeFirst = ofSymbols(symbol("large", 1, 10), symbol("small", 5, 8));
    assertEquals("small", largeFirst.summary("A.java", 5, 8));
  }

  @Test
  @DisplayName("load: a missing or unreadable file is EMPTY; a good one parses")
  void load(@TempDir final Path dir) throws Exception {
    assertSame(CodeGraph.EMPTY, CodeGraph.load(dir.resolve("none.json")));
    final Path bad = Files.writeString(dir.resolve("bad.json"), "{not json");
    assertSame(CodeGraph.EMPTY, CodeGraph.load(bad));
    final Path good = Files.writeString(dir.resolve("g.json"), GRAPH);
    assertEquals("File A.", CodeGraph.load(good).file("A.java").summary());
    assertEquals("", CodeGraph.EMPTY.version());
  }
}
