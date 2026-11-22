package com.lantz.airouter.code;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("CodeChunker")
class CodeChunkerTest {

  private final CodeChunker chunker = new CodeChunker();

  private static String lines(final int from, final int to, final String prefix) {
    return IntStream.rangeClosed(from, to)
        .mapToObj(i -> prefix + i)
        .collect(Collectors.joining("\n"));
  }

  @Test
  @DisplayName("language comes from the extension; unknown or missing extensions give null")
  void language() {
    assertEquals("java", CodeChunker.language("src/A.java"));
    assertEquals("markdown", CodeChunker.language("README.MD"));
    assertEquals("javascript", CodeChunker.language("a/b.jsx"));
    assertNull(CodeChunker.language("Makefile"));
    assertNull(CodeChunker.language("dir.d/file"));
    assertNull(CodeChunker.language("x.bin"));
    // Ai-router#24: properties files can hold secrets; they aren't indexed.
    assertNull(CodeChunker.language("src/main/resources/application.properties"));
  }

  @Test
  @DisplayName("Java: a field declared after a method gets its own chunk (Ai-router#24)")
  void lateFields() {
    final List<CodeChunk> chunks =
        chunker.chunk(
            "L.java",
            "class L {\n  int a;\n  void run() {}\n  private static final int MAX = 3, MIN = 1;\n}\n");
    assertTrue(
        chunks.stream().anyMatch(c -> c.symbol().equals("L.MAX, MIN") && c.kind().equals("field")),
        chunks.toString());
    assertTrue(chunks.stream().noneMatch(c -> c.symbol().equals("L.a")), "a is in the header");
  }

  @Test
  @DisplayName("Java: a type chunk with fields, then one chunk per method and constructor")
  void javaMembers() {
    final String src =
        """
        package p;

        /** A thing. */
        public class Thing {
          private int x;

          /** Makes one. */
          public Thing(int x) {
            this.x = x;
          }

          int get() {
            return x;
          }

          record Pair(String a, int b) {
            String both(String sep, int n) { return a + sep + b; }
          }
        }
        """;
    final List<CodeChunk> chunks = chunker.chunk("src/p/Thing.java", src);
    assertEquals("Thing", chunks.get(0).symbol());
    assertEquals("type", chunks.get(0).kind());
    assertEquals(3, chunks.get(0).startLine());
    assertTrue(chunks.get(0).code().contains("private int x;"));
    assertEquals("Thing.Thing(int)", chunks.get(1).symbol());
    assertEquals("constructor", chunks.get(1).kind());
    assertEquals(7, chunks.get(1).startLine(), "Javadoc included");
    assertEquals("Thing.get()", chunks.get(2).symbol());
    assertEquals("method", chunks.get(2).kind());
    final CodeChunk nested = chunks.get(chunks.size() - 1);
    assertEquals("Thing.Pair.both(String, int)", nested.symbol());
    assertEquals(
        "Thing.Pair",
        chunks.stream().filter(c -> c.kind().equals("type")).toList().get(1).symbol());
  }

  @Test
  @DisplayName("Java: a type without methods is one chunk; long methods are split into windows")
  void javaLongMethodAndInterface() {
    final String body = lines(1, 150, "    int v");
    final String src =
        "class Big {\n  void run() {\n" + body.replace("\n", ";\n") + ";\n  }\n}\ninterface I {}\n";
    final List<CodeChunk> chunks = chunker.chunk("Big.java", src);
    final List<CodeChunk> run =
        chunks.stream().filter(c -> c.symbol().equals("Big.run()")).toList();
    assertTrue(run.size() >= 3, "split into windows");
    assertEquals(2, run.get(0).startLine());
    assertEquals(run.get(0).startLine() + CodeChunker.WINDOW - 1, run.get(0).endLine());
    assertEquals(
        run.get(0).endLine() - CodeChunker.OVERLAP + 1, run.get(1).startLine(), "overlapping");
    assertEquals(
        "I", chunks.get(chunks.size() - 1).symbol(), "an interface without methods is one chunk");
  }

  @Test
  @DisplayName("Java that does not parse, or has no type, falls back to the line chunker")
  void javaFallback() {
    final List<CodeChunk> broken = chunker.chunk("X.java", "class X { void a( {\n}\n");
    assertEquals(1, broken.size());
    assertEquals("X.java", broken.get(0).symbol());
    assertEquals("section", broken.get(0).kind());
    final List<CodeChunk> empty = chunker.chunk("package-info.java", "package p;\n");
    assertEquals("section", empty.get(0).kind());
  }

  @Test
  @DisplayName("Python: cuts at def/class, named by the first definition, packed up to a window")
  void python() {
    final String src =
        "import os\n\ndef a():\n    return 1\n\nclass B:\n    pass\n" + lines(1, 70, "x = ") + "\n";
    final List<CodeChunk> chunks = chunker.chunk("tool.py", src);
    assertEquals(2, chunks.size());
    assertEquals("def a():", chunks.get(0).symbol(), "named by its first definition");
    assertEquals(1, chunks.get(0).startLine());
    assertTrue(chunks.get(0).code().contains("import os"), "small sections are packed together");
    assertEquals("class B:", chunks.get(1).symbol(), "a pack past the window starts a new chunk");
    assertEquals(6, chunks.get(1).startLine());
  }

  @Test
  @DisplayName("a long section without cut points is split into windows; blank pieces dropped")
  void longSectionAndBlank() {
    final List<CodeChunk> chunks = chunker.chunk("notes.md", lines(1, 250, "word "));
    assertTrue(chunks.size() >= 4);
    assertEquals("notes.md", chunks.get(0).symbol(), "no heading: the file name");
    assertTrue(chunker.chunk("blank.md", "\n\n   \n").isEmpty());
  }

  @Test
  @DisplayName("files without a boundary pattern cut after blank lines")
  void blankLineCuts() {
    final String src = lines(1, 50, "a") + "\n\n" + lines(1, 50, "b") + "\n";
    final List<CodeChunk> chunks = chunker.chunk("Makefile", src);
    assertEquals(2, chunks.size());
    assertEquals("b1", chunks.get(1).code().lines().findFirst().orElseThrow());
  }

  @Test
  @DisplayName("a long first definition line is abbreviated")
  void longSymbol() {
    final String def = "def f(" + "a, ".repeat(60) + "):";
    final List<CodeChunk> chunks = chunker.chunk("f.py", "# header\n" + def + "\n    pass\n");
    assertEquals(100, chunks.get(0).symbol().length());
  }
}
