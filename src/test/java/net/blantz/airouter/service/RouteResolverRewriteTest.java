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
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.AdditionalAnswers.returnsFirstArg;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import net.blantz.airouter.classifier.FollowUp;
import net.blantz.airouter.classifier.PromptClassifier;
import net.blantz.airouter.memory.PendingToolCallStore;
import net.blantz.airouter.memory.SessionMemoryStore;
import net.blantz.protocol.backend.ChatTurn;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("RouteResolver with the search rewrite")
class RouteResolverRewriteTest {

  private static final String REWRITE = "JDK 27 new features";
  private final RoutingFixture f = new RoutingFixture();
  private final AtomicInteger calls = new AtomicInteger();

  @BeforeEach
  void setUp() {
    f.store(new SessionMemoryStore(30)).probe().provider("local").build();
    f.memory.useClientHistory(
        "s",
        List.of(
            new ChatTurn("user", "What is new in JDK 28?"), new ChatTurn("assistant", "Lots.")));
    f.resolver.setSearchRewriter(
        new SearchRewriter(
            (system, user) -> {
              calls.incrementAndGet();
              return REWRITE;
            },
            5_000));
  }

  @Test
  @DisplayName("the probe gets a second look with the rewrite, and the agents search it too")
  void probesRewrite() {
    when(f.ragProbe.hasRelevantDocuments(REWRITE)).thenReturn(true);
    final RouteDecision d =
        f.resolver.classified(f.resolver.resolve("And what about 27?", "auto", "s"));
    assertAll(
        () -> assertEquals("rag", d.category()),
        () -> assertEquals(REWRITE, d.searchParams().get(FollowUp.SEARCH_REWRITE)),
        () -> assertEquals(1, calls.get()));
  }

  @Test
  @DisplayName("a request that never searches never calls the model")
  void lazy() {
    f.resolver.resolve("And what about 27?", "auto", "s");
    assertEquals(0, calls.get());
  }

  @Test
  @DisplayName("no rewrite for a route that doesn't search, a tool match or a sessionless request")
  void notEligible() {
    assertAll(
        () -> assertSame(SearchRewrite.NONE, f.resolver.resolve("and 27?", "coder", "s").rewrite()),
        () -> assertSame(SearchRewrite.NONE, f.resolver.resolve("and 27?", "auto", null).rewrite()),
        () ->
            assertSame(
                SearchRewrite.NONE, f.resolver.resolve("and 27?", "auto", "s:scorer").rewrite()));
  }

  @Test
  @DisplayName("without a rewriter nothing is rewritten")
  void withoutARewriterNothingIsRewritten() {
    final RoutingFixture bare = new RoutingFixture().store(new SessionMemoryStore(30));
    bare.build();
    assertSame(SearchRewrite.NONE, bare.resolver.resolve("and 27?", "auto", "s").rewrite());
  }

  @Test
  @DisplayName(
      "a request without a session, or a scorer's, is not rewritten, whatever memory could say for it")
  void aSessionlessRequestIsNotRewritten() {
    final PromptClassifier classifier = mock(PromptClassifier.class);
    final ConversationMemoryService memory = mock(ConversationMemoryService.class);
    final KeywordToolDispatcher tools = mock(KeywordToolDispatcher.class);
    when(classifier.decide(anyString()))
        .thenReturn(new PromptClassifier.Decision("fast", "test", false));
    when(classifier.announce(any())).then(returnsFirstArg());
    when(memory.routingText(anyString(), any(), anyBoolean())).then(returnsFirstArg());
    when(memory.searchText(anyString(), any(), anyString())).then(returnsFirstArg());
    when(memory.history(any()))
        .thenReturn(
            List.of(
                dev.langchain4j.data.message.UserMessage.from("What is new in JDK 28?"),
                dev.langchain4j.data.message.AiMessage.from("Lots.")));
    final RouteResolver resolver = new RouteResolver(classifier, null, memory, tools, null);
    resolver.setSearchRewriter(new SearchRewriter((system, user) -> REWRITE, 5_000));
    assertSame(SearchRewrite.NONE, resolver.resolve("and 27?", "auto", null).rewrite());
    assertSame(SearchRewrite.NONE, resolver.resolve("and 27?", "auto", "s:scorer").rewrite());
    assertNotSame(SearchRewrite.NONE, resolver.resolve("and 27?", "auto", "s").rewrite());
  }

  @Test
  @DisplayName("a reply to a held tool call is not rewritten, though no tool matches it by itself")
  void aReplyToAHeldCallIsNotRewritten() {
    final PromptClassifier classifier = mock(PromptClassifier.class);
    final ConversationMemoryService memory = mock(ConversationMemoryService.class);
    final KeywordToolDispatcher tools = mock(KeywordToolDispatcher.class);
    when(classifier.decide(anyString()))
        .thenReturn(new PromptClassifier.Decision("fast", "test", false));
    when(classifier.announce(any())).then(returnsFirstArg());
    when(memory.routingText(anyString(), any(), anyBoolean())).then(returnsFirstArg());
    when(memory.searchText(anyString(), any(), anyString())).then(returnsFirstArg());
    when(memory.history(any()))
        .thenReturn(
            List.of(
                dev.langchain4j.data.message.UserMessage.from("What is new in JDK 28?"),
                dev.langchain4j.data.message.AiMessage.from("Lots.")));
    when(tools.isConfirmationReply("yes", "s")).thenReturn(true);
    final RouteResolver resolver = new RouteResolver(classifier, null, memory, tools, null);
    resolver.setSearchRewriter(new SearchRewriter((system, user) -> REWRITE, 5_000));
    assertSame(SearchRewrite.NONE, resolver.resolve("yes", "auto", "s").rewrite());
    assertNotSame(SearchRewrite.NONE, resolver.resolve("sure thing", "auto", "s").rewrite());
  }

  @Test
  @DisplayName("every route that may search gets a rewrite: no alias, auto, rag, brainiac, plan")
  void searchingRoutesGetARewrite() {
    for (final String hint : new String[] {null, "auto", "rag", "brainiac", "planner"}) {
      assertNotSame(
          SearchRewrite.NONE,
          f.resolver.resolve("and 27?", hint, "s").rewrite(),
          String.valueOf(hint));
    }
  }

  @Test
  @DisplayName("no rewrite for the fast alias, a tool match or a reply to a held tool call")
  void toolsAndFastGetNoRewrite() {
    final PendingToolCallStore pending = new PendingToolCallStore(10);
    final RoutingFixture held = new RoutingFixture().store(new SessionMemoryStore(30));
    held.pending(pending).build();
    held.memory.useClientHistory(
        "s",
        List.of(
            new ChatTurn("user", "What is new in JDK 28?"), new ChatTurn("assistant", "Lots.")));
    held.resolver.setSearchRewriter(new SearchRewriter((system, user) -> REWRITE, 5_000));
    pending.put(
        "s", "image_edit", new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode());

    when(f.mcpTools.findMcpTool("weather?")).thenReturn("get_weather_forecast");
    when(f.mcpTools.findMcpTool("What is new in JDK 28?\nthat one")).thenReturn("image_edit");
    assertAll(
        () -> assertSame(SearchRewrite.NONE, f.resolver.resolve("and 27?", "fast", "s").rewrite()),
        () -> assertSame(SearchRewrite.NONE, f.resolver.resolve("weather?", "auto", "s").rewrite()),
        () -> assertSame(SearchRewrite.NONE, f.resolver.resolve("that one", "auto", "s").rewrite()),
        () -> assertSame(SearchRewrite.NONE, held.resolver.resolve("yes", "auto", "s").rewrite()),
        () ->
            assertNotSame(
                SearchRewrite.NONE,
                held.resolver.resolve("and 27?", "auto", "s").rewrite(),
                "the same session, when the message isn't a reply to the held call"));
  }

  /** An unclassified auto decision for a fresh prompt, with the keyword verdict given. */
  private static RouteDecision fresh(final String prompt, final String category) {
    return new RouteDecision(
        prompt,
        "s",
        "auto",
        Role.AUTO,
        prompt,
        prompt,
        new PromptClassifier.Decision(category, "test", false),
        null,
        null,
        false,
        null,
        null,
        false);
  }

  private static SearchRewrite rewriteAnswering(final String query, final AtomicInteger starts) {
    return new SearchRewrite(
        () -> {
          starts.incrementAndGet();
          return java.util.concurrent.CompletableFuture.completedFuture(query);
        },
        1_000,
        System::currentTimeMillis);
  }

  @Test
  @DisplayName("classifying starts the rewrite for a route that searches, and for no other")
  void onlySearchingRoutesStartTheRewrite() {
    final AtomicInteger starts = new AtomicInteger();
    final SearchRewrite rewrite = rewriteAnswering(null, starts);
    f.resolver.classified(fresh("write code", "code").withRewrite(rewrite));
    assertEquals(0, starts.get());
    f.resolver.classified(fresh("a plan", "plan").withRewrite(rewrite));
    assertEquals(1, starts.get());
  }

  @Test
  @DisplayName("the probe's second look needs a rewrite, and needs it to match")
  void theSecondLookNeedsAMatch() {
    // A rewrite that came to nothing: the probe isn't asked a second time.
    assertEquals(
        "fast",
        f.resolver
            .classified(
                fresh("fact?", "probe").withRewrite(rewriteAnswering(null, new AtomicInteger())))
            .category());
    verify(f.ragProbe, never()).hasRelevantDocuments(org.mockito.ArgumentMatchers.isNull());
    // A rewrite the knowledge base doesn't cover either: fast.
    assertEquals(
        "fast",
        f.resolver
            .classified(
                fresh("fact?", "probe")
                    .withRewrite(rewriteAnswering("JDK 28 features", new AtomicInteger())))
            .category());
    verify(f.ragProbe).hasRelevantDocuments("JDK 28 features");
  }

  @Test
  @DisplayName("the rules' own match is enough: the rewrite isn't probed")
  void rulesFirst() {
    when(f.ragProbe.hasRelevantDocuments(org.mockito.ArgumentMatchers.anyString()))
        .thenReturn(true);
    final RouteDecision d =
        f.resolver.classified(f.resolver.resolve("And what about 27?", "auto", "s"));
    assertEquals("rag", d.category());
    verify(f.ragProbe, never()).hasRelevantDocuments(REWRITE);
  }

  @Test
  @DisplayName("a rewrite equal to the search text, or after an empty search, isn't a second lane")
  void notSecondLane() {
    final RouteDecision d = f.resolver.resolve("And what about 27?", "auto", "s");
    final SearchRewrite same =
        new SearchRewrite(
            () -> java.util.concurrent.CompletableFuture.completedFuture(d.searchText()),
            1_000,
            System::currentTimeMillis);
    assertAll(
        () -> assertNull(d.withRewrite(same).searchRewrite()),
        () -> assertNull(d.afterEmptySearch().searchParams().get(FollowUp.SEARCH_REWRITE)),
        () ->
            assertSame(
                SearchRewrite.NONE,
                new RouteDecision(
                        "p", null, null, null, "p", "p", null, null, null, false, null, null, false,
                        false, null)
                    .rewrite()));
  }
}
