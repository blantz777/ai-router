package com.lantz.airouter.code;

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

  private static CodeGraph graph() throws Exception {
    return CodeGraph.parse(new ObjectMapper().readTree(GRAPH));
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
