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
package net.blantz.airouter.service;

import static net.blantz.airouter.service.RoutingFixture.plain;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.rag.content.Content;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import net.blantz.airouter.TestTokenStream;
import net.blantz.airouter.agents.RagAgent;
import net.blantz.airouter.classifier.PromptClassifier;
import net.blantz.airouter.rag.RagSources;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("RagRouteHandler")
class RagRouteHandlerTest {

  private final RagAgent agent = mock(RagAgent.class);
  private final RagRouteHandler handler = new RagRouteHandler(agent);
  private final List<String> pieces = new ArrayList<>();

  private static RouteDecision explicit(final String prompt) {
    return new RouteDecision(
        prompt,
        "s",
        "rag",
        Role.RAG,
        prompt,
        prompt,
        new PromptClassifier.Decision("fast", "test", false),
        null,
        null,
        false,
        "rag",
        null,
        false);
  }

  private static Content document() {
    return Content.from(
        TextSegment.from(
            "IDIC means…",
            Metadata.from(Map.of("path", "memory-alpha/IDIC.md", "source", "memory-alpha"))));
  }

  private static List<Content> noMatch() {
    return List.of(Content.from(RagSources.NO_MATCHING_DOCUMENTS));
  }

  @Test
  @DisplayName("a chunk without a text segment counts as nothing found")
  void segmentless() {
    final Content empty = mock(Content.class);
    assertTrue(RagRouteHandler.nothingFound(List.of(empty)));
  }

  @Test
  @DisplayName("asked by name with no documents: the pieces only, no empty sources line")
  void explicitNoSources() {
    when(agent.answerStream(eq("s"), eq("q"), any())).thenReturn(TestTokenStream.of("A"));
    handler.stream(explicit("q"), "s", "q", pieces::add);
    assertEquals(List.of("A"), pieces);
  }

  @Test
  @DisplayName("asked by name: the documents it drew on follow the answer")
  void explicitSources() {
    when(agent.answerStream(eq("s"), eq("q"), any()))
        .thenReturn(TestTokenStream.grounded(List.of(document()), List.of(), "A"));
    handler.stream(explicit("q"), "s", "q", pieces::add);
    assertEquals(List.of("A", "\n\n**Sources:** IDIC (memory-alpha)"), pieces);
  }

  @Test
  @DisplayName("asked by name, nothing found: the agent's answer stands")
  void explicitNothingFound() {
    when(agent.answerStream(eq("s"), eq("q"), any()))
        .thenReturn(TestTokenStream.grounded(noMatch(), List.of(), "No document matched."));
    handler.stream(explicit("q"), "s", "q", pieces::add);
    assertEquals("No document matched.", pieces.get(0));
  }

  @Test
  @DisplayName("nothing found and no piece streamed: still no documents")
  void nothingFoundWithoutPieces() {
    when(agent.answerStream(eq("s"), eq("q"), any()))
        .thenReturn(TestTokenStream.grounded(noMatch(), List.of()));
    assertThrows(
        RagRouteHandler.NoDocuments.class,
        () -> handler.stream(plain("q", "s"), "s", "q", pieces::add));
    assertEquals(List.of(), pieces);
  }
}
