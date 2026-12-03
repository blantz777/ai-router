package com.lantz.airouter.code;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("CodeGraph (edge cases)")
class CodeGraphMutationTest {

  private static CodeGraph parse(final String json) throws Exception {
    return CodeGraph.parse(new ObjectMapper().readTree(json));
  }

  private static String symbols(final String... nodes) {
    return "{\"nodes\": [" + String.join(",", nodes) + "]}";
  }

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
  @DisplayName("an /understand graph's embed key is its version")
  void embedKey() throws Exception {
    assertEquals("abc@2026-11-01", parse(CodeGraphTest.GRAPH).embedKey("A.java"));
  }

  @Test
  @DisplayName("nodes without a path, unknown sources and same-file edges add nothing")
  void edges() throws Exception {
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
  @DisplayName("summary: one shared line is an overlap; touching a symbol's end isn't")
  void overlapOfOne() throws Exception {
    final CodeGraph g = parse(symbols(symbol("big", 1, 40)));
    assertEquals("big", g.summary("A.java", 40, 50));
    assertEquals("", g.summary("A.java", 41, 45));
  }

  @Test
  @DisplayName("summary: an equal overlap keeps the earlier symbol unless the later is smaller")
  void ties() throws Exception {
    final CodeGraph g =
        parse(symbols(symbol("outer", 1, 40), symbol("run", 10, 20), symbol("mid", 5, 30)));
    assertEquals("run", g.summary("A.java", 12, 14));
    final CodeGraph same = parse(symbols(symbol("first", 1, 10), symbol("second", 11, 20)));
    assertEquals("first", same.summary("A.java", 10, 11), "same size, same overlap");
    final CodeGraph smallFirst = parse(symbols(symbol("small", 5, 8), symbol("large", 1, 10)));
    assertEquals("small", smallFirst.summary("A.java", 5, 8));
    final CodeGraph largeFirst = parse(symbols(symbol("large", 1, 10), symbol("small", 5, 8)));
    assertEquals("small", largeFirst.summary("A.java", 5, 8));
  }
}
