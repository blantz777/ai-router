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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import dev.langchain4j.rag.content.Content;
import dev.langchain4j.rag.query.Query;
import java.util.List;
import java.util.concurrent.ExecutionException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("CodeContextRetriever")
class CodeContextRetrieverTest {

  private final CodeSearchService search = mock(CodeSearchService.class);
  private final CodeSearchProperties props = new CodeSearchProperties();
  private final CodeContextRetriever retriever = new CodeContextRetriever(search, props);

  static CodeSearchService.CodeHit hit(final String summary) {
    return new CodeSearchService.CodeHit(
        0.6,
        "r",
        "A.java",
        "java",
        "method",
        "A.run()",
        3,
        9,
        summary,
        "void run() {}",
        CodeGraph.FileInfo.NONE);
  }

  private static Query inSession(final String session) {
    return Query.from(
        "q",
        dev.langchain4j.rag.query.Metadata.from(
            dev.langchain4j.data.message.UserMessage.from("q"), session, List.of()));
  }

  @AfterEach
  void clearInterrupt() {
    Thread.interrupted();
  }

  @Test
  @DisplayName("a session scoped to a project searches only that repo")
  void scopedToProject() throws Exception {
    final ProjectScope scope = new ProjectScope();
    scope.set("sess", "Ai-router");
    retriever.setProjectScope(scope);
    when(search.contextSearch(eq("q"), eq("Ai-router"), eq(4), eq(0.2), eq(0.45), eq(0.2)))
        .thenReturn(List.of(hit("x")));
    assertEquals(1, retriever.retrieve(inSession("sess")).size());
    // A query that names no session can't be scoped: every repo.
    when(search.contextSearch(eq("q"), isNull(), eq(4), eq(0.2), eq(0.45), eq(0.2)))
        .thenReturn(List.of(hit("x"), hit("y")));
    assertEquals(2, retriever.retrieve(Query.from("q")).size());
  }

  @Test
  @DisplayName("without a project scope, a session's query searches every repo")
  void withoutAProjectScopeEveryRepoIsSearched() throws Exception {
    when(search.contextSearch(eq("q"), isNull(), eq(4), eq(0.2), eq(0.45), eq(0.2)))
        .thenReturn(List.of(hit("")));
    assertEquals(1, retriever.retrieve(inSession("sess")).size());
  }

  @Test
  @DisplayName("matching code becomes content with its location, summary and fenced code")
  void content() throws Exception {
    when(search.contextSearch(eq("how does run work"), isNull(), eq(4), eq(0.2), eq(0.45), eq(0.2)))
        .thenReturn(List.of(hit("Runs A."), hit("")));
    final List<Content> found;
    try (CodeLogCapture logs = new CodeLogCapture(CodeContextRetriever.class)) {
      found = retriever.retrieve(Query.from("how does run work"));
      assertEquals(1, logs.events("Code context: {} chunk(s)").size(), "what was added is logged");
    }
    assertEquals(
        "From the user's code: r/A.java:3-9 — A.run()\nRuns A.\n```java\nvoid run() {}\n```",
        found.get(0).textSegment().text());
    assertEquals(
        "From the user's code: r/A.java:3-9 — A.run()\n```java\nvoid run() {}\n```",
        found.get(1).textSegment().text());
  }

  @Test
  @DisplayName("no match, disabled, a failure or an interrupt all add nothing")
  void nothing() throws Exception {
    when(search.contextSearch(any(), any(), anyInt(), anyDouble(), anyDouble(), anyDouble()))
        .thenReturn(List.of())
        .thenThrow(new ExecutionException(new RuntimeException("down")))
        .thenThrow(new InterruptedException());
    try (CodeLogCapture logs = new CodeLogCapture(CodeContextRetriever.class)) {
      assertTrue(retriever.retrieve(Query.from("a")).isEmpty());
      assertTrue(retriever.retrieve(Query.from("b")).isEmpty());
      assertTrue(retriever.retrieve(Query.from("c")).isEmpty());
      assertEquals(0, logs.events("Code context: {} chunk(s)").size(), "nothing added, no line");
    }
    assertTrue(Thread.interrupted());

    final CodeSearchService unused = mock(CodeSearchService.class);
    final CodeSearchProperties off = new CodeSearchProperties();
    off.getContext().setEnabled(false);
    assertTrue(new CodeContextRetriever(unused, off).retrieve(Query.from("d")).isEmpty());
    verifyNoInteractions(unused);
  }
}
