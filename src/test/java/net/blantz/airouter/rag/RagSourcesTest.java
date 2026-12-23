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
package net.blantz.airouter.rag;

import static org.junit.jupiter.api.Assertions.*;

import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.rag.content.Content;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("RagSources")
class RagSourcesTest {

  private static Content doc(String... kv) {
    Map<String, Object> m = new HashMap<>();
    for (int i = 0; i < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
    return Content.from(TextSegment.from("text", Metadata.from(m)));
  }

  @Test
  @DisplayName("names each document once, in order, linking RSS items")
  void line() {
    List<Content> contents = new ArrayList<>();
    contents.add(doc("path", "memory-alpha/Borg.md", "source", "memory-alpha"));
    contents.add(doc("path", "memory-alpha/Borg.md", "source", "memory-alpha"));
    contents.add(doc("path", "baeldung/www.baeldung.com/jpa/index.html", "source", "baeldung"));
    contents.add(
        doc(
            "path", "macrumors/feed_1.xml",
            "source", "macrumors",
            "link", "https://example.com/a_(b)"));
    contents.add(doc("path", "notes/README", "source", "notes"));
    contents.add(doc("path", "x/feed.xml", "link", "javascript:alert(1)"));
    contents.add(Content.from("No document in the knowledge base matched this question."));
    contents.add(null);
    assertEquals(
        "\n\n**Sources:** Borg (memory-alpha); jpa (baeldung);"
            + " [macrumors](https://example.com/a_(b%29); README (notes); feed",
        RagSources.line(contents));
  }

  @Test
  @DisplayName("is empty without paths and stops at five documents")
  void emptyAndCapped() {
    assertEquals("", RagSources.line(null));
    assertEquals("", RagSources.line(List.of(Content.from("no path"))));
    List<Content> many = new ArrayList<>();
    for (int i = 0; i < 8; i++) many.add(doc("path", "s/d" + i + ".md", "source", "s"));
    assertEquals("\n\n**Sources:** d0 (s); d1 (s); d2 (s); d3 (s); d4 (s)", RagSources.line(many));
  }

  @Test
  @DisplayName("titles: file stem, index page's folder, a feed's source; source equal to title")
  void titles() {
    assertAll(
        () -> assertEquals("index", RagSources.title("index.html", "s")),
        () -> assertEquals("a", RagSources.title("a.xml", "")),
        () -> assertEquals("a", RagSources.title("a.xml", null)),
        () -> assertEquals(".hidden", RagSources.title(".hidden", "s")),
        () ->
            assertEquals(
                "\n\n**Sources:** s",
                RagSources.line(List.of(doc("path", "s/s.md", "source", "s")))),
        () ->
            assertEquals(
                "\n\n**Sources:** [a (b) c](http://x/)",
                RagSources.line(List.of(doc("path", "s/a [b] c.md", "link", "http://x/")))));
  }

  @Test
  @DisplayName("skips null contents and blank paths; the first of a path's chunks names it")
  void skipsAndFirstWins() {
    List<Content> contents = new ArrayList<>();
    contents.add(null);
    contents.add(org.mockito.Mockito.mock(Content.class));
    contents.add(doc("path", " ", "source", "blank"));
    contents.add(doc("path", "a.md", "source", "x"));
    contents.add(doc("path", "a.md", "source", "y"));
    contents.add(doc("path", "b.md", "source", " "));
    contents.add(doc("path", "c.md"));
    assertEquals("\n\n**Sources:** a (x); b; c", RagSources.line(contents));
  }

  @Test
  @DisplayName("titles: a dot-file or a file without a dot is never taken for a feed")
  void dotlessAndDotFiles() {
    assertAll(
        () -> assertEquals(".xml", RagSources.title(".xml", "src")),
        () -> assertEquals("xml", RagSources.title("xml", "src")),
        () -> assertEquals("src", RagSources.title("f.XML", "src")),
        () -> assertEquals("f", RagSources.title("f.xml", " ")),
        () -> assertEquals("docs", RagSources.title("docs/Index.md", "s")));
  }
}
