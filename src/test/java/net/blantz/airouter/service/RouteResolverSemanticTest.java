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

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import net.blantz.airouter.classifier.PromptClassifier;
import net.blantz.airouter.classifier.SemanticRouter;
import net.blantz.airouter.memory.SessionMemoryStore;
import net.blantz.protocol.backend.ChatTurn;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("RouteResolver with the semantic router")
class RouteResolverSemanticTest {

  private final SemanticRouter router = mock(SemanticRouter.class);
  private final RoutingFixture f = new RoutingFixture().semantic(router);

  @Test
  @DisplayName("a semantic tool route replaces the keyword match")
  void toolRoute() {
    f.build();
    when(f.mcpTools.findMcpTool("will it rain in Seattle?")).thenReturn(null);
    when(router.tool("will it rain in Seattle?", null))
        .thenReturn(new SemanticRouter.ToolChoice("get_weather_forecast", false));
    RouteDecision d = f.resolver.resolve("will it rain in Seattle?", "auto", "s");
    assertEquals("get_weather_forecast", d.directTool());
  }

  @Test
  @DisplayName("a confident non-tool route drops the keyword match and skips the context match")
  void notATool() {
    f.store(new SessionMemoryStore(30)).build();
    f.memory.useClientHistory("s", List.of(new ChatTurn("user", "weather in Boston")));
    when(f.mcpTools.findMcpTool("What happened at the Battle of Scarif?")).thenReturn("web_search");
    when(router.tool("What happened at the Battle of Scarif?", "web_search"))
        .thenReturn(new SemanticRouter.ToolChoice(null, true));
    // The previous turn would match a tool, were it looked at.
    when(f.mcpTools.findMcpTool("weather in Boston\nWhat happened at the Battle of Scarif?"))
        .thenReturn("get_weather_forecast");
    RouteDecision d = f.resolver.resolve("What happened at the Battle of Scarif?", "auto", "s");
    assertAll(() -> assertNull(d.directTool()), () -> assertNull(d.contextTool()));
    verify(f.mcpTools, never())
        .findMcpTool("weather in Boston\nWhat happened at the Battle of Scarif?");
  }

  @Test
  @DisplayName("an unsure result still looks for a context tool")
  void unsureLooksInContext() {
    f.store(new SessionMemoryStore(30)).build();
    f.memory.useClientHistory("s", List.of(new ChatTurn("user", "weather in Boston")));
    when(f.mcpTools.findMcpTool("what about in Tampa?")).thenReturn(null);
    when(f.mcpTools.findMcpTool("weather in Boston\nwhat about in Tampa?"))
        .thenReturn("get_weather_forecast");
    when(router.tool("what about in Tampa?", null))
        .thenReturn(new SemanticRouter.ToolChoice(null, false));
    RouteDecision d = f.resolver.resolve("what about in Tampa?", "auto", "s");
    assertEquals("get_weather_forecast", d.contextTool());
  }

  @Test
  @DisplayName("scorer sessions never ask the semantic router for a tool")
  void scorer() {
    f.build();
    f.resolver.resolve("weather in Boston", "auto", "s" + RouteDecision.SCORER_SUFFIX);
    verify(router, never()).tool(anyString(), any());
  }

  @Test
  @DisplayName(
      "auto is classified by the semantic router, given the keyword decision to fall back to")
  void classifies() {
    f.probe().build();
    final String prompt = "Write a Java method that reverses a linked list";
    when(f.mcpTools.findMcpTool(prompt)).thenReturn(null);
    when(router.tool(prompt, null)).thenReturn(new SemanticRouter.ToolChoice(null, true));
    when(router.decide(eq(prompt), any(PromptClassifier.Decision.class)))
        .thenReturn(new PromptClassifier.Decision("code", "semantic", false));
    RouteDecision d = f.resolver.classified(f.resolver.resolve(prompt, "auto", null));
    assertEquals("code", d.category());
    final PromptClassifier.Decision keyword = f.classifier.decide(prompt);
    verify(router).decide(prompt, keyword);
  }

  @Test
  @DisplayName("a semantic probe goes through the RAG probe")
  void probe() {
    f.probe().build();
    when(f.mcpTools.findMcpTool("Who was Surak?")).thenReturn(null);
    when(router.tool("Who was Surak?", null)).thenReturn(new SemanticRouter.ToolChoice(null, true));
    when(router.decide(eq("Who was Surak?"), any()))
        .thenReturn(new PromptClassifier.Decision("probe", "semantic", false));
    when(f.ragProbe.hasRelevantDocuments("Who was Surak?")).thenReturn(true);
    assertEquals(
        "rag",
        f.resolver.classified(f.resolver.resolve("Who was Surak?", "auto", null)).category());
  }
}
