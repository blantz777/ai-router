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

  /**
   * The chunks of a method {@code m()} that starts at line {@code start} and spans {@code length}.
   */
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
  @DisplayName("language comes from the extension; unknown or missing extensions give null")
  void language() {
    assertEquals("java", CodeChunker.language("src/A.java"));
    assertEquals("markdown", CodeChunker.language("README.MD"));
    assertEquals("javascript", CodeChunker.language("a/b.jsx"));
    assertNull(CodeChunker.language("Makefile"));
    assertNull(CodeChunker.language("dir.d/file"));
    assertNull(CodeChunker.language("x.bin"));
    assertEquals("markdown", CodeChunker.language(".md"), "a hidden file's extension counts");
    assertNull(CodeChunker.language("md"), "a bare name is not an extension");
    assertNull(CodeChunker.language("java"));
    assertNull(CodeChunker.language("dir/java"));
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
  @DisplayName("Java: a method of exactly MAX_LINES is one chunk; one line more makes two windows")
  void aMethodIsSplitOnlyPastMaxLines() {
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
  @DisplayName("Java: a method's length decides the split, not how far down the file it ends")
  void aShortMethodFarDownTheFileIsOneChunk() {
    final List<CodeChunk> chunks = method(20, 90);
    assertEquals(1, chunks.size());
    assertEquals(20, chunks.get(0).startLine());
    assertEquals(109, chunks.get(0).endLine());
  }

  @Test
  @DisplayName("Java: a long block of fields is capped at MAX_LINES, not split")
  void aLongTypeHeaderIsCapped() {
    final StringBuilder src = new StringBuilder("class F {\n");
    for (int i = 0; i < 120; i++) src.append("  int f").append(i).append(";\n");
    src.append("  void m() {}\n}\n");
    final CodeChunk type = chunker.chunk("F.java", src.toString()).get(0);
    assertEquals("type", type.kind());
    assertEquals(1, type.startLine());
    assertEquals(CodeChunker.MAX_LINES, type.endLine());
  }

  @Test
  @DisplayName("Java with lone carriage returns: the parser's extra lines are skipped, no failure")
  void loneCarriageReturnsAreOneLine() {
    // JavaParser counts a lone CR as a line end; the chunker splits at LF only.
    final List<CodeChunk> chunks =
        chunker.chunk("A.java", "class A {\r  int x;\r  void f() {\r  }\r}\r");
    assertEquals(1, chunks.size(), chunks.toString());
    assertEquals("A", chunks.get(0).symbol());
  }

  @Test
  @DisplayName("only .java files are parsed as Java")
  void javaInAnotherFileIsNotParsed() {
    final List<CodeChunk> chunks = chunker.chunk("notes.md", "class A {}\n");
    assertEquals(1, chunks.size());
    assertEquals("section", chunks.get(0).kind());
    assertEquals("notes.md", chunks.get(0).symbol());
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
    // A file that fails late still has a partial tree; its types must not be used.
    for (final String src :
        List.of(
            "class X { int a; }\nclass",
            "class X {\n  void a() {}\n  void b( {}\n}\n",
            "class X { int a; } }\n",
            // These keep their type in the parser's partial tree.
            "class X { void f() { int = 3; } }\n",
            "class X {\n  void f() { foo(; }\n}\n")) {
      assertTrue(
          chunker.chunk("X.java", src).stream().allMatch(c -> c.kind().equals("section")), src);
    }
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
  @DisplayName("a pattern language cuts at its definitions only, not at blank lines")
  void aBlankLineInsideADefinitionIsNoCut() {
    final String src =
        "def a():\n"
            + lines(1, 40, "    x = ")
            + "\n\n"
            + lines(1, 40, "    y = ")
            + "\ndef b():\n"
            + lines(1, 10, "    z = ");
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
  @DisplayName("after the first pack, sections are packed again up to the window")
  void laterSectionsArePackedUpToTheWindowToo() {
    final String src =
        "def s0():\n"
            + lines(1, 39, "    a = ")
            + "\ndef s1():\n"
            + lines(1, 29, "    b = ")
            + "\ndef s2():\n"
            + lines(1, 4, "    c = ")
            + "\ndef s3():\n"
            + lines(1, 4, "    d = ");
    final List<CodeChunk> chunks = chunker.chunk("s.py", src);
    assertEquals(2, chunks.size(), chunks.toString());
    assertEquals("def s0():", chunks.get(0).symbol());
    assertEquals(40, chunks.get(0).endLine());
    assertEquals("def s1():", chunks.get(1).symbol());
    assertEquals(41, chunks.get(1).startLine());
    assertEquals(80, chunks.get(1).endLine());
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
  @DisplayName("without a pattern, a file with no blank line has no cut")
  void withoutABlankLineThereIsNoCut() {
    final List<CodeChunk> chunks = chunker.chunk("Makefile", lines(1, 80, "line"));
    assertEquals(1, chunks.size());
    assertEquals(80, chunks.get(0).endLine());
  }

  @Test
  @DisplayName("sections that together are exactly WINDOW lines stay one chunk")
  void sectionsOfExactlyAWindowStayTogether() {
    final List<CodeChunk> chunks =
        chunker.chunk("Makefile", lines(1, 30, "a") + "\n\n" + lines(1, 29, "b"));
    assertEquals(1, chunks.size(), chunks.toString());
    assertEquals(60, chunks.get(0).endLine());
  }

  @Test
  @DisplayName("after two blank lines the cut is at the next line with text, not the second blank")
  void aRunOfBlankLinesEndsTheChunkBeforeIt() {
    final List<CodeChunk> chunks =
        chunker.chunk("Makefile", lines(1, 60, "a") + "\n\n\n" + lines(1, 9, "b"));
    assertEquals(2, chunks.size(), chunks.toString());
    assertEquals(62, chunks.get(0).endLine());
    assertEquals(63, chunks.get(1).startLine());
  }

  @Test
  @DisplayName("a long first definition line is abbreviated")
  void longSymbol() {
    final String def = "def f(" + "a, ".repeat(60) + "):";
    final List<CodeChunk> chunks = chunker.chunk("f.py", "# header\n" + def + "\n    pass\n");
    assertEquals(100, chunks.get(0).symbol().length());
  }
}
