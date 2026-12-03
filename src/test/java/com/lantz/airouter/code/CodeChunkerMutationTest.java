package com.lantz.airouter.code;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("CodeChunker (edge cases)")
class CodeChunkerMutationTest {

  private final CodeChunker chunker = new CodeChunker();

  private static String repeat(final int count, final String prefix) {
    return IntStream.rangeClosed(1, count)
        .mapToObj(i -> prefix + i)
        .collect(Collectors.joining("\n"));
  }

  /** A class whose method {@code m()} starts at {@code start} and spans {@code length} lines. */
  private List<CodeChunk> method(final int start, final int length) {
    final StringBuilder src = new StringBuilder("class M {\n");
    for (int line = 2; line < start; line++) src.append("  int f").append(line).append(";\n");
    src.append("  void m() {\n");
    for (int i = 0; i < length - 2; i++) src.append("    int v").append(i).append(";\n");
    src.append("  }\n}\n");
    return chunker.chunk("M.java", src.toString()).stream()
        .filter(c -> c.symbol().equals("M.m()"))
        .toList();
  }

  @Test
  @DisplayName("language: a hidden file's extension counts; a bare name never does")
  void language() {
    assertEquals("markdown", CodeChunker.language(".md"));
    assertNull(CodeChunker.language("md"));
    assertNull(CodeChunker.language("java"));
    assertNull(CodeChunker.language("dir/java"));
  }

  @Test
  @DisplayName("only .java files are parsed as Java")
  void javaOnlyForJavaFiles() {
    final List<CodeChunk> chunks = chunker.chunk("notes.md", "class A {}\n");
    assertEquals(1, chunks.size());
    assertEquals("section", chunks.get(0).kind());
    assertEquals("notes.md", chunks.get(0).symbol());
  }

  @Test
  @DisplayName("Java that does not parse is never chunked by its partial tree")
  void brokenJava() {
    for (final String src :
        List.of(
            "class X { int a; }\nclass",
            "class X {\n  void a() {}\n  void b( {}\n}\n",
            "class X { int a; } }\n")) {
      assertTrue(
          chunker.chunk("X.java", src).stream().allMatch(c -> c.kind().equals("section")), src);
    }
  }

  @Test
  @DisplayName("a 100-line method is one chunk; 101 lines make exactly two windows")
  void splitBoundary() {
    final List<CodeChunk> hundred = method(2, 100);
    assertEquals(1, hundred.size());
    assertEquals(2, hundred.get(0).startLine());
    assertEquals(101, hundred.get(0).endLine());
    final List<CodeChunk> over = method(2, 101);
    assertEquals(2, over.size(), over.toString());
    assertEquals(2, over.get(0).startLine());
    assertEquals(61, over.get(0).endLine());
    assertEquals(52, over.get(1).startLine());
    assertEquals(102, over.get(1).endLine());
  }

  @Test
  @DisplayName("a 90-line method starting further down is still one chunk")
  void laterMethodNotSplit() {
    final List<CodeChunk> chunks = method(20, 90);
    assertEquals(1, chunks.size());
    assertEquals(20, chunks.get(0).startLine());
    assertEquals(109, chunks.get(0).endLine());
  }

  @Test
  @DisplayName("a long header is capped at MAX_LINES lines")
  void headerCap() {
    final StringBuilder src = new StringBuilder("class F {\n");
    for (int i = 0; i < 120; i++) src.append("  int f").append(i).append(";\n");
    src.append("  void m() {}\n}\n");
    final CodeChunk type = chunker.chunk("F.java", src.toString()).get(0);
    assertEquals("type", type.kind());
    assertEquals(1, type.startLine());
    assertEquals(CodeChunker.MAX_LINES, type.endLine());
  }

  @Test
  @DisplayName("lines JavaParser counts that split() doesn't (lone CR) are skipped, not a crash")
  void carriageReturns() {
    final List<CodeChunk> chunks =
        chunker.chunk("A.java", "class A {\r  int x;\r  void f() {\r  }\r}\r");
    assertEquals(1, chunks.size(), chunks.toString());
    assertEquals("A", chunks.get(0).symbol());
  }

  @Test
  @DisplayName("a pattern language cuts at its definitions only, not at blank lines")
  void patternIgnoresBlankLines() {
    final String src =
        "def a():\n"
            + repeat(40, "    x = ")
            + "\n\n"
            + repeat(40, "    y = ")
            + "\ndef b():\n"
            + repeat(10, "    z = ");
    final List<CodeChunk> chunks = chunker.chunk("t.py", src);
    assertEquals(2, chunks.size(), chunks.toString());
    assertEquals("def a():", chunks.get(0).symbol());
    assertEquals(1, chunks.get(0).startLine());
    assertEquals(82, chunks.get(0).endLine());
    assertEquals("def b():", chunks.get(1).symbol());
    assertEquals(83, chunks.get(1).startLine());
    assertEquals(93, chunks.get(1).endLine());
  }

  @Test
  @DisplayName("without a pattern, only a line after a blank one is a cut")
  void blankCutsNeedABlankLine() {
    final List<CodeChunk> chunks = chunker.chunk("Makefile", repeat(80, "line"));
    assertEquals(1, chunks.size());
    assertEquals(80, chunks.get(0).endLine());
  }

  @Test
  @DisplayName("a pack of exactly WINDOW lines stays one chunk")
  void packOfExactlyWindow() {
    final List<CodeChunk> chunks =
        chunker.chunk("Makefile", repeat(30, "a") + "\n\n" + repeat(29, "b"));
    assertEquals(1, chunks.size(), chunks.toString());
    assertEquals(60, chunks.get(0).endLine());
  }

  @Test
  @DisplayName("after the first pack, sections are packed again up to the window")
  void secondPack() {
    final String src =
        "def s0():\n"
            + repeat(39, "    a = ")
            + "\ndef s1():\n"
            + repeat(29, "    b = ")
            + "\ndef s2():\n"
            + repeat(4, "    c = ")
            + "\ndef s3():\n"
            + repeat(4, "    d = ");
    final List<CodeChunk> chunks = chunker.chunk("s.py", src);
    assertEquals(2, chunks.size(), chunks.toString());
    assertEquals("def s0():", chunks.get(0).symbol());
    assertEquals(40, chunks.get(0).endLine());
    assertEquals("def s1():", chunks.get(1).symbol());
    assertEquals(41, chunks.get(1).startLine());
    assertEquals(80, chunks.get(1).endLine());
  }

  @Test
  @DisplayName("a second blank line is no cut: the cut is at the next non-blank line")
  void doubleBlankLine() {
    final List<CodeChunk> chunks =
        chunker.chunk("Makefile", repeat(60, "a") + "\n\n\n" + repeat(9, "b"));
    assertEquals(2, chunks.size(), chunks.toString());
    assertEquals(62, chunks.get(0).endLine());
    assertEquals(63, chunks.get(1).startLine());
  }
}
