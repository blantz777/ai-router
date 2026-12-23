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

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import net.blantz.airouter.TestTokenStream;
import net.blantz.airouter.classifier.FollowUp;
import net.blantz.airouter.classifier.PromptClassifier;
import net.blantz.airouter.config.LogCapture;
import net.blantz.airouter.memory.PendingToolCallStore;
import net.blantz.airouter.memory.SessionMemoryStore;
import net.blantz.protocol.backend.ChatTurn;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
@DisplayName("RouteResolver")
class RouteResolverTest {

  private final RoutingFixture f = new RoutingFixture();
  private final List<String> pieces = new ArrayList<>();

  private static final String PREVIOUS = "Summariize his main JPA course";
  private static final String PROMPT = "Provide me a more detailed contents of the course";
  private static final String JOINED = PREVIOUS + "\n" + PROMPT;
  private static final String EXCHANGE = PREVIOUS + "\nLearn Spring Data JPA\n" + PROMPT;

  /** A fixture with memory, the probe, and the JPA course exchange in session {@code sess-c}. */
  private RoutingFixture withCourseHistory() {
    f.store(new SessionMemoryStore(30)).probe().provider("local").build();
    f.memory.useClientHistory(
        "sess-c",
        List.of(
            new ChatTurn("user", PREVIOUS), new ChatTurn("assistant", "Learn Spring Data JPA")));
    return f;
  }

  private static PromptClassifier.Decision verdict(final String category, final boolean fallback) {
    return new PromptClassifier.Decision(category, "test", fallback);
  }

  /**
   * An unclassified {@code auto} decision for session {@code s} as {@code resolve} hands it over,
   * written out so a test can choose texts and a keyword verdict the session's memory wouldn't
   * give.
   */
  private static RouteDecision resolved(
      final String prompt,
      final String routingText,
      final String searchText,
      final PromptClassifier.Decision keyword) {
    return new RouteDecision(
        prompt,
        "s",
        "auto",
        Role.AUTO,
        routingText,
        searchText,
        keyword,
        null,
        null,
        false,
        null,
        null,
        false);
  }

  @Nested
  @DisplayName("news questions (Ai-router#31)")
  class RecentNews {

    private static final String NEWS = "What's new in this week's Java news?";

    @Test
    @DisplayName("recent items in the knowledge base turn a web_search match into rag, dated")
    void recentItemsGoToRag() {
      f.store(new SessionMemoryStore(30)).probe().build();
      f.memory.useClientHistory("s", List.of(new ChatTurn("user", "weather in Boston")));
      when(f.mcpTools.findMcpTool(NEWS)).thenReturn("web_search");
      // The previous turn would match a tool too: a question answered from recent items runs none.
      when(f.mcpTools.findMcpTool("weather in Boston\n" + NEWS)).thenReturn("web_search");
      when(f.ragProbe.hasRecentDocuments(anyString(), any())).thenReturn(true);

      final java.time.Instant before = java.time.Instant.now().minus(java.time.Duration.ofDays(8));
      final RouteDecision d = f.resolver.resolve(NEWS, "auto", "s");

      assertAll(
          () -> assertNull(d.directTool()),
          () -> assertNull(d.contextTool()),
          () -> assertTrue(d.isClassified()),
          () -> assertEquals("rag", f.resolver.classified(d).category()),
          () -> assertFalse(d.publishedSince().isBefore(before)),
          () -> assertEquals(d.publishedSince(), d.searchParams().get(FollowUp.PUBLISHED_SINCE)),
          () -> assertEquals(d.publishedSince(), d.afterToolStep().publishedSince()));
    }

    @Test
    @DisplayName(
        "a news question answered from recent items says so in the log; one that isn't, not")
    void theLogSaysWhenRecentItemsAnswer() {
      f.probe().build();
      when(f.mcpTools.findMcpTool(NEWS)).thenReturn("web_search");
      final List<String> lines;
      try (LogCapture log = new LogCapture(RouteResolver.class)) {
        when(f.ragProbe.hasRecentDocuments(anyString(), any())).thenReturn(false);
        f.resolver.resolve(NEWS, "auto", "s");
        assertTrue(
            log.lines().stream().noneMatch(l -> l.contains("recent items")), "no recent items");
        when(f.ragProbe.hasRecentDocuments(anyString(), any())).thenReturn(true);
        f.resolver.resolve(NEWS, "auto", "s");
        lines = log.lines().stream().filter(l -> l.contains("recent items")).toList();
      }
      assertEquals(1, lines.size());
      assertTrue(
          lines.get(0).startsWith("Route: a news question with recent items since "), lines.get(0));
    }

    @Test
    @DisplayName("no recent match, an explicit web search, no time words or another alias keep it")
    void otherwiseTheWebSearchStays() {
      f.probe().build();
      when(f.mcpTools.findMcpTool(anyString())).thenReturn("web_search");

      assertAll(
          () -> assertEquals("web_search", f.resolver.resolve(NEWS, "auto", "s").directTool()),
          () ->
              assertEquals(
                  "web_search",
                  f.resolver
                      .resolve("Search the web for this week's Java news", "auto", "s")
                      .directTool()),
          () ->
              assertEquals(
                  "web_search",
                  f.resolver.resolve("Who is the current CEO of Intel?", "auto", "s").directTool()),
          () -> assertEquals("web_search", f.resolver.resolve(NEWS, "fast", "s").directTool()),
          () -> assertNull(f.resolver.resolve(NEWS, "auto", "s").publishedSince()));
      verify(f.ragProbe, times(2)).hasRecentDocuments(eq(NEWS), any());
    }

    @Test
    @DisplayName("recent items change nothing for another alias, tool, a web ask or no time words")
    void recentItemsDontMatterOtherwise() {
      f.probe().build();
      when(f.mcpTools.findMcpTool(anyString())).thenReturn("web_search");
      when(f.ragProbe.hasRecentDocuments(anyString(), any())).thenReturn(true);
      final String noTimeWords = "Who is the current CEO of Intel?";

      assertAll(
          () -> assertEquals("web_search", f.resolver.resolve(NEWS, "fast", "s").directTool()),
          () -> assertEquals("web_search", f.resolver.resolve(NEWS, null, "s").directTool()),
          () ->
              assertEquals(
                  "web_search",
                  f.resolver
                      .resolve("Search the web for this week's Java news", "auto", "s")
                      .directTool()),
          () ->
              assertEquals(
                  "web_search", f.resolver.resolve(noTimeWords, "auto", "s").directTool()));
      verify(f.ragProbe, never()).hasRecentDocuments(eq(noTimeWords), any());

      when(f.mcpTools.findMcpTool(NEWS)).thenReturn("get_weather_forecast");
      final RouteDecision otherTool = f.resolver.resolve(NEWS, "auto", "s");
      assertAll(
          () -> assertNull(otherTool.publishedSince()),
          () -> assertEquals("get_weather_forecast", otherTool.directTool()));
    }

    @Test
    @DisplayName("without a probe nothing is asked")
    void noProbe() {
      f.build();
      when(f.mcpTools.findMcpTool(NEWS)).thenReturn("web_search");
      assertEquals("web_search", f.resolver.resolve(NEWS, "auto", "s").directTool());
    }
  }

  @Nested
  @DisplayName("resolve")
  class Resolve {

    @Test
    @DisplayName("short aliases resolve case-insensitively; others have no role")
    void aliases() {
      assertAll(
          () -> assertEquals(Role.PLAN, RouteResolver.aliasRole("Planner")),
          () -> assertEquals(Role.AUTO, RouteResolver.aliasRole("AUTO")),
          () -> assertNull(RouteResolver.aliasRole("claude-sonnet-4-6")),
          () -> assertNull(RouteResolver.aliasRole(null)));
    }

    @Test
    @DisplayName("an attached file doesn't decide the route: the typed words are classified")
    void attachedFileDoesNotRoute() {
      final String prompt =
          "Add a line at the end of this file.\n\n```markdown README.md\n# Docs\nlots of docs\n```";
      f.decides("Add a line at the end of this file.", "code").build();
      final RouteDecision d = f.resolver.classified(f.resolver.resolve(prompt, "auto", "s"));
      assertAll(
          () -> assertEquals("code", d.category()),
          () -> assertEquals(prompt, d.prompt()),
          () -> assertEquals("Add a line at the end of this file.", d.searchText()),
          () -> assertEquals("```x\ny\n```", RouteResolver.typedText("```x\ny\n```")));
    }

    @Test
    @DisplayName("a non-auto alias carries its category; auto and registry models do not")
    void aliasCategory() {
      f.build();
      assertAll(
          () -> assertEquals("rag", f.resolver.resolve("q", "documents", "s").category()),
          () -> assertNull(f.resolver.resolve("q", "auto", "s").category()),
          () -> assertNull(f.resolver.resolve("q", "gpt-oss:120b", "s").category()),
          () -> assertFalse(f.resolver.resolve("q", "auto", "s").isClassified()));
    }

    @Test
    @DisplayName("a sessionless resolve reads no memory and looks for no context tool")
    void sessionless() {
      f.store(spy(new SessionMemoryStore(30))).build();
      when(f.mcpTools.findMcpTool("what about its size?")).thenReturn(null);
      RouteDecision d = f.resolver.resolve("what about its size?", "auto", null);
      assertAll(
          () -> assertEquals("what about its size?", d.routingText()),
          () -> assertNull(d.contextTool()),
          () -> assertFalse(d.confirmationReply()),
          () -> assertFalse(d.isScorer()));
    }

    @Test
    @DisplayName("with a session, the previous turn's tool and a reply to a held call are found")
    void sessionFindsContextToolAndConfirmation() {
      PendingToolCallStore pending = new PendingToolCallStore(10);
      f.store(new SessionMemoryStore(30)).pending(pending).build();
      f.memory.useClientHistory("s", List.of(new ChatTurn("user", "make that image darker")));
      pending.put(
          "s", "image_edit", new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode());
      when(f.mcpTools.findMcpTool("yes")).thenReturn(null);
      when(f.mcpTools.findMcpTool("make that image darker\nyes")).thenReturn("image_edit");

      RouteDecision d = f.resolver.resolve("yes", "auto", "s");
      assertAll(
          () -> assertEquals("image_edit", d.contextTool()),
          () -> assertTrue(d.confirmationReply()));

      // Without a session there is no conversation to look in, so nothing is asked about one.
      KeywordToolDispatcher tools = spy(f.tools);
      new RouteResolver(f.classifier, null, f.memory, tools).resolve("yes", "auto", null);
      verify(tools, never()).findToolInContext(anyString(), isNull());
      verify(tools, never()).isConfirmationReply(anyString(), isNull());
    }

    @Test
    @DisplayName("a prompt that names a tool itself isn't matched through the previous turn")
    void aDirectToolMatchSkipsTheContextMatch() {
      f.store(new SessionMemoryStore(30)).build();
      f.memory.useClientHistory("s", List.of(new ChatTurn("user", "make that image darker")));
      when(f.mcpTools.findMcpTool(anyString())).thenReturn("image_edit");
      when(f.mcpTools.findMcpTool("weather in Paris")).thenReturn("get_weather_forecast");

      RouteDecision d = f.resolver.resolve("weather in Paris", "auto", "s");
      assertAll(
          () -> assertEquals("get_weather_forecast", d.directTool()),
          () -> assertNull(d.contextTool()));
    }

    @Test
    @DisplayName("without a search rewriter a decision has no rewrite")
    void noRewriterNoRewrite() {
      f.build();
      assertSame(SearchRewrite.NONE, f.resolver.resolve("q", "auto", "s").rewrite());
    }

    @Test
    @DisplayName("a continuation carries its joined routing text and search parameters")
    void continuationTexts() {
      withCourseHistory().decides(PROMPT, "brainiac", true);
      RouteDecision d = f.resolver.resolve(PROMPT, null, "sess-c");
      assertAll(
          () -> assertTrue(d.isJoined()),
          () -> assertEquals(JOINED, d.routingText()),
          () -> assertEquals(EXCHANGE, d.searchText()),
          () -> assertEquals(EXCHANGE, d.searchParams().get(FollowUp.SEARCH_TEXT)));
    }

    @Test
    @DisplayName("a request to speak the answer is left out of routing and search, not joined")
    void spokenAskStripped() {
      f.build();
      RouteDecision d = f.resolver.resolve("What is Java JPA? Speak the response", null, "s");
      assertAll(
          () -> assertFalse(d.isJoined()),
          () -> assertEquals("What is Java JPA", d.routingText()),
          () -> assertEquals("What is Java JPA", d.searchParams().get(FollowUp.SEARCH_TEXT)));
    }

    @Test
    @DisplayName("a fresh prompt searches as typed, so added skill text is never searched")
    void freshPromptSearchesAsTyped() {
      f.build();
      assertEquals(
          "What is IDIC?",
          f.resolver.resolve("What is IDIC?", null, "s").searchParams().get(FollowUp.SEARCH_TEXT));
    }
  }

  @Nested
  @DisplayName("specialistCategory")
  class SpecialistCategory {

    @Test
    @DisplayName("specialist aliases resolve; fast, auto, unknown, Claude and null do not")
    void allSpecialistAliases() {
      f.build();
      RouteResolver r = f.resolver;
      assertAll(
          () -> assertEquals("plan", r.specialistCategory("planner")),
          () -> assertEquals("code", r.specialistCategory("coder")),
          () -> assertEquals("review", r.specialistCategory("review")),
          () -> assertEquals("review", r.specialistCategory("critic")),
          () -> assertEquals("rag", r.specialistCategory("rag")),
          () -> assertEquals("rag", r.specialistCategory("documents")),
          () -> assertNull(r.specialistCategory("fast")),
          () -> assertNull(r.specialistCategory("auto")),
          () -> assertNull(r.specialistCategory("unknown-xyz")),
          () -> assertNull(r.specialistCategory("claude-opus-4-6")),
          () -> assertNull(r.specialistCategory(null)));
    }
  }

  @Nested
  @DisplayName("streamingCategory (auto classification)")
  class StreamingCategory {

    @Test
    @DisplayName("auto classified as a specialist returns that category")
    void autoSpecialist() {
      f.decides("write a function to sort", "code").build();
      assertEquals("code", f.resolver.streamingCategory("AUTO", "write a function to sort", null));
    }

    @Test
    @DisplayName("with a session, a follow-up is classified and probed with the previous question")
    void followUpRoutedWithPreviousQuestion() {
      f.store(new SessionMemoryStore(30)).probe().build();
      f.memory.useClientHistory(
          "sess-fu",
          List.of(
              new ChatTurn("user", "What does IDIC stand for?"),
              new ChatTurn("assistant", "Infinite Diversity in Infinite Combinations.")));
      f.decides("What does IDIC stand for?\nWhat does its symbol look like?", "probe");
      when(f.ragProbe.hasRelevantDocuments(
              "What does IDIC stand for?\nInfinite Diversity in Infinite Combinations.\n"
                  + "What does its symbol look like?"))
          .thenReturn(true);

      assertEquals(
          "rag",
          f.resolver.streamingCategory("auto", "What does its symbol look like?", "sess-fu"));
    }

    @Test
    @DisplayName("without a session store the prompt is classified as is")
    void noStoreClassifiesPrompt() {
      f.decides("what does its symbol look like?", "fast").build();
      assertNull(f.resolver.streamingCategory("auto", "what does its symbol look like?", "x"));
    }

    @Test
    @DisplayName("auto classified as fast returns null (live fast stream)")
    void autoFast() {
      f.decides("hello", "fast").build();
      assertNull(f.resolver.streamingCategory("auto", "hello", null));
    }

    @Test
    @DisplayName("auto probe with a knowledge-base match returns rag")
    void autoProbeRag() {
      f.probe().decides("What is IDIC?", "probe").build();
      when(f.ragProbe.hasRelevantDocuments("What is IDIC?")).thenReturn(true);
      assertEquals("rag", f.resolver.streamingCategory("auto", "What is IDIC?", null));
    }

    @Test
    @DisplayName("without a RagProbe bean, probe means fast")
    void noProbeBeanMeansFast() {
      f.decides("What is IDIC?", "probe").build();
      assertNull(f.resolver.streamingCategory("auto", "What is IDIC?", null));
    }

    @Test
    @DisplayName("non-auto hints resolve without classifying the prompt")
    void nonAutoUsesAliasOnly() {
      f.build();
      assertAll(
          () -> assertEquals("plan", f.resolver.streamingCategory("planner", "x", "s")),
          () -> assertNull(f.resolver.streamingCategory("fast", "x", "s")),
          () -> assertNull(f.resolver.streamingCategory(null, "x", "s")));
      verify(f.classifier, never()).decide(anyString());
      assertEquals(0, f.resolver.rememberedCount());
    }

    @Test
    @DisplayName("a signal-less continuation is probed with the previous question → rag")
    void continuationGoesToRag() {
      withCourseHistory().decides(PROMPT, "brainiac", true).decides(JOINED, "brainiac", true);
      when(f.ragProbe.hasRelevantDocuments(EXCHANGE)).thenReturn(true);
      assertEquals("rag", f.resolver.streamingCategory("auto", PROMPT, "sess-c"));
    }

    @Test
    @DisplayName("a short follow-up with no signal routes as its previous question would")
    void shortFollowUpRoutesLikeItsQuestion() {
      f.store(new SessionMemoryStore(30)).probe().build();
      f.memory.useClientHistory(
          "sess-py",
          List.of(
              new ChatTurn("user", "Is Java fast?"),
              new ChatTurn("assistant", "Java is fast once the JIT warms up.")));
      f.decides("Is Java fast?\nHow about Python?", "brainiac", true)
          .decides("Is Java fast?", "probe");
      // The knowledge base doesn't cover it: probe → fast, as "Is Java fast?" alone would.
      assertNull(f.resolver.streamingCategory("auto", "How about Python?", "sess-py"));
      verify(f.classifier).decide("Is Java fast?");
    }

    @Test
    @DisplayName("a short follow-up keeps the default when its previous question matched nothing")
    void shortFollowUpAfterUnmatchedQuestion() {
      f.store(new SessionMemoryStore(30)).probe().build();
      f.memory.useClientHistory(
          "sess-np",
          List.of(new ChatTurn("user", "Tell me something"), new ChatTurn("assistant", "Sure.")));
      // The previous question's own guess at a route counts for nothing when it matched no signal.
      f.decides("Tell me something\nand another?", "brainiac", true)
          .decides("Tell me something", "code", true);
      assertEquals("brainiac", f.resolver.streamingCategory("auto", "and another?", "sess-np"));
    }

    @Test
    @DisplayName("a continuation the knowledge base doesn't cover stays on brainiac")
    void continuationProbeMissStaysBrainiac() {
      withCourseHistory().decides(PROMPT, "brainiac", true).decides(JOINED, "brainiac", true);
      assertEquals("brainiac", f.resolver.streamingCategory("auto", PROMPT, "sess-c"));
      verify(f.ragProbe).hasRelevantDocuments(EXCHANGE);
    }

    @Test
    @DisplayName("a joined prompt with a real brainiac signal is not probed")
    void joinedSignalNotProbed() {
      withCourseHistory().decides(PROMPT, "brainiac", true).decides(JOINED, "brainiac");
      assertEquals("brainiac", f.resolver.streamingCategory("auto", PROMPT, "sess-c"));
      verify(f.ragProbe, never()).hasRelevantDocuments(anyString());
    }

    @Test
    @DisplayName("a joined prompt the classifier sends to a specialist keeps it")
    void joinedSpecialist() {
      withCourseHistory().decides(PROMPT, "brainiac", true).decides(JOINED, "plan");
      assertEquals("plan", f.resolver.streamingCategory("auto", PROMPT, "sess-c"));
    }

    @Test
    @DisplayName("classifying an already classified decision changes nothing")
    void classifiedIsIdempotent() {
      f.decides("q", "fast").build();
      RouteDecision once = f.resolver.classified(f.resolver.resolve("q", "auto", "s"));
      assertSame(once, f.resolver.classified(once));
      verify(f.classifier, times(1)).announce(any());
    }
  }

  @Nested
  @DisplayName("classified: follow-ups and the probe")
  class ClassifiedFollowUps {

    @Test
    @DisplayName("a follow-up whose joined text has a signal keeps that route, even when short")
    void aJoinedSignalIsKept() {
      f.decides("prev question\nand go?", "code").decides("prev question", "plan").build();
      final RouteDecision d =
          resolved("and go?", "prev question\nand go?", "and go?", verdict("fast", true));
      assertEquals("code", f.resolver.classified(d).category());
    }

    @Test
    @DisplayName("a follow-up is logged as one, a fresh prompt isn't")
    void theLogSaysWhenAPromptIsAFollowUp() {
      f.decides("prev question\nand go?", "code").decides("typed prompt", "code").build();
      try (LogCapture log = new LogCapture(RouteResolver.class)) {
        f.resolver.classified(
            resolved("typed prompt", "typed prompt", "typed prompt", verdict("code", false)));
        assertTrue(log.lines().stream().noneMatch(l -> l.contains("follow-up")), "a fresh prompt");
        f.resolver.classified(
            resolved("and go?", "prev question\nand go?", "and go?", verdict("code", false)));
        assertEquals(
            List.of("Dispatch: follow-up — routing with the previous question session=s"),
            log.lines().stream().filter(l -> l.contains("follow-up")).toList());
      }
    }

    @Test
    @DisplayName("a short unmatched follow-up takes its previous question's route")
    void aShortFollowUpTakesItsQuestionsRoute() {
      f.decides("Is Java fast?\nHow about Python?", "brainiac", true)
          .decides("Is Java fast?", "code")
          .build();
      final RouteDecision d =
          resolved(
              "How about Python?",
              "Is Java fast?\nHow about Python?",
              "How about Python?",
              verdict("brainiac", true));
      assertEquals("code", f.resolver.classified(d).category());
    }

    @Test
    @DisplayName("six words, or a joined text that doesn't end in the message: the default stays")
    void aLongOrOddFollowUpKeepsTheDefault() {
      final String six = "one two three four five six";
      f.decides("Is Java fast?\n" + six, "brainiac", true)
          .decides("Is Java fast?\nfive words or so", "brainiac", true)
          .decides("Is Java fast?", "code")
          .build();
      assertAll(
          () ->
              assertEquals(
                  "brainiac",
                  f.resolver
                      .classified(
                          resolved(six, "Is Java fast?\n" + six, six, verdict("brainiac", true)))
                      .category()),
          () ->
              assertEquals(
                  "brainiac",
                  f.resolver
                      .classified(
                          resolved(
                              "or so",
                              "Is Java fast?\nfive words or so",
                              "or so",
                              verdict("brainiac", true)))
                      .category()));
    }

    @Test
    @DisplayName("a joined probe searches the follow-up's search text; a fresh one the prompt")
    void whatTheProbeSearches() {
      f.probe().decides("prev\nwhat about it", "probe").build();
      when(f.ragProbe.hasRelevantDocuments("FOLLOW UP SEARCH")).thenReturn(true);
      when(f.ragProbe.hasRelevantDocuments("typed prompt")).thenReturn(true);
      assertAll(
          () ->
              assertEquals(
                  "rag",
                  f.resolver
                      .classified(
                          resolved(
                              "what about it",
                              "prev\nwhat about it",
                              "FOLLOW UP SEARCH",
                              verdict("fast", true)))
                      .category()),
          () ->
              assertEquals(
                  "rag",
                  f.resolver
                      .classified(
                          resolved(
                              "typed prompt", "typed prompt", "OTHER", verdict("probe", false)))
                      .category()));
      verify(f.ragProbe, never()).hasRelevantDocuments("OTHER");
    }

    @Test
    @DisplayName("only a joined brainiac default with no signal is probed")
    void onlyAJoinedUnmatchedDefaultIsProbed() {
      f.probe()
          .decides("prev words here\nmore please now go", "brainiac")
          .decides("prev words here\nand this other thing right now", "code", true)
          .build();
      when(f.ragProbe.hasRelevantDocuments(anyString())).thenReturn(true);
      assertAll(
          () ->
              assertEquals(
                  "brainiac",
                  f.resolver
                      .classified(resolved("deep q", "deep q", "deep q", verdict("brainiac", true)))
                      .category(),
                  "a fresh prompt on the default"),
          () ->
              assertEquals(
                  "brainiac",
                  f.resolver
                      .classified(
                          resolved(
                              "more please now go",
                              "prev words here\nmore please now go",
                              "s",
                              verdict("brainiac", false)))
                      .category(),
                  "a follow-up with a brainiac signal"),
          () ->
              assertEquals(
                  "code",
                  f.resolver
                      .classified(
                          resolved(
                              "and this other thing right now",
                              "prev words here\nand this other thing right now",
                              "s",
                              verdict("code", true)))
                      .category(),
                  "a follow-up on another route"));
      verify(f.ragProbe, never()).hasRelevantDocuments(anyString());
    }
  }

  @Nested
  @DisplayName("the decision is computed once per request")
  class OncePerRequest {

    @Test
    @DisplayName("dispatch(auto): one decide, one classifier log, one probe, one tool lookup")
    void dispatchAuto() {
      f.probe().decides("What is IDIC?", "probe").build();
      when(f.ragProbe.hasRelevantDocuments("What is IDIC?")).thenReturn(true);
      when(f.ragAgent.answer(eq("s"), eq("What is IDIC?"), any()))
          .thenReturn(
              dev.langchain4j.service.Result.<String>builder().content("rag reply").build());

      assertEquals("rag reply", f.service.routing().dispatch("What is IDIC?", "auto", "s"));

      verify(f.classifier, times(1)).decide("What is IDIC?");
      verify(f.classifier, times(1)).announce(any());
      verify(f.ragProbe, times(1)).hasRelevantDocuments(anyString());
      verify(f.mcpTools, times(1)).findMcpTool("What is IDIC?");
    }

    @Test
    @DisplayName("dispatch(auto) of a continuation reads memory and classifies once")
    void dispatchContinuation() {
      SessionMemoryStore store = spy(new SessionMemoryStore(30));
      f.store(store).probe().provider("local");
      f.decides(PROMPT, "brainiac", true).decides(JOINED, "brainiac", true).build();
      f.memory.useClientHistory(
          "sess-c",
          List.of(
              new ChatTurn("user", PREVIOUS), new ChatTurn("assistant", "Learn Spring Data JPA")));
      when(f.ragProbe.hasRelevantDocuments(EXCHANGE)).thenReturn(true);
      when(f.ragAgent.answer(eq("sess-c"), eq(PROMPT), any()))
          .thenReturn(dev.langchain4j.service.Result.<String>builder().content("outline").build());
      clearInvocations(store);

      assertEquals("outline", f.service.routing().dispatch(PROMPT, "auto", "sess-c"));

      verify(f.classifier, times(1)).decide(PROMPT);
      verify(f.classifier, times(1)).decide(JOINED);
      verify(f.classifier, times(1)).announce(any());
      verify(f.ragProbe, times(1)).hasRelevantDocuments(EXCHANGE);
      // routing text, search text and the context-tool lookup — not once more per step
      verify(store, times(3)).getMessages("sess-c");
      verify(f.ragAgent)
          .answer(
              eq("sess-c"), eq(PROMPT), argThat(p -> EXCHANGE.equals(p.get(FollowUp.SEARCH_TEXT))));
    }

    @Test
    @DisplayName("resolveStreamingCategory + streamByCategory (OpenAI): classified once, reused")
    void streamingPairWithSession() {
      SessionMemoryStore store = spy(new SessionMemoryStore(30));
      f.store(store).probe().decides("What is IDIC?", "probe").build();
      when(f.ragProbe.hasRelevantDocuments("What is IDIC?")).thenReturn(true);
      when(f.ragAgent.answerStream(eq("s"), eq("What is IDIC?"), any()))
          .thenReturn(TestTokenStream.of("Infinite ", "Diversity"));

      String category = f.service.routing().resolveStreamingCategory("auto", "What is IDIC?", "s");
      assertEquals(1, f.resolver.rememberedCount());
      clearInvocations(store);
      f.service.routing().streamByCategory(category, "s", "What is IDIC?", pieces::add);

      assertAll(
          () -> assertEquals("rag", category),
          () -> assertEquals(List.of("Infinite ", "Diversity"), pieces),
          () -> verify(f.classifier, times(1)).decide(anyString()),
          () -> verify(f.classifier, times(1)).announce(any()),
          () -> verify(f.ragProbe, times(1)).hasRelevantDocuments(anyString()),
          () -> verify(f.mcpTools, times(1)).findMcpTool(anyString()),
          () -> verify(store, never()).getMessages(anyString()),
          () -> assertEquals(0, f.resolver.rememberedCount()));
    }

    @Test
    @DisplayName("resolveStreamingCategory + routeByCategory (Anthropic shape) share it too")
    void streamingPairRouteByCategory() {
      f.decides("write a sorting function in java", "code").build();
      when(f.coderAgent.code("s", "write a sorting function in java"))
          .thenReturn(TestTokenStream.of("code"));

      String category =
          f.service
              .routing()
              .resolveStreamingCategory("auto", "write a sorting function in java", "s");
      assertEquals(
          "code",
          f.service.routing().routeByCategory(category, "s", "write a sorting function in java"));
      verify(f.classifier, times(1)).decide(anyString());
      verify(f.classifier, times(1)).announce(any());
    }

    @Test
    @DisplayName("a sessionless resolve (Ollama shape) still classifies and probes only once")
    void sessionlessStreamingPair() {
      f.probe().decides("What is IDIC?", "probe").build();
      when(f.ragProbe.hasRelevantDocuments("What is IDIC?")).thenReturn(true);
      when(f.ragAgent.answerStream(eq("s"), eq("What is IDIC?"), any()))
          .thenReturn(TestTokenStream.of("a"));

      String category = f.service.routing().resolveStreamingCategory("auto", "What is IDIC?", null);
      assertEquals(0, f.resolver.rememberedCount());
      f.service.routing().streamByCategory(category, "s", "What is IDIC?", pieces::add);

      verify(f.classifier, times(1)).announce(any());
      verify(f.ragProbe, times(1)).hasRelevantDocuments(anyString());
    }
  }

  @Nested
  @DisplayName("remembered streaming decisions")
  class Remembered {

    @Test
    @DisplayName("are taken once; the next call resolves afresh")
    void takenOnce() {
      f.decides("q", "fast").build();
      f.resolver.streamingCategory("auto", "q", "s");
      RouteDecision first = f.resolver.decisionFor("s", "q");
      RouteDecision second = f.resolver.decisionFor("s", "q");
      assertAll(() -> assertTrue(first.isClassified()), () -> assertFalse(second.isClassified()));
    }

    @Test
    @DisplayName("only match the same session and prompt")
    void keyedBySessionAndPrompt() {
      f.decides("q", "fast").build();
      f.resolver.streamingCategory("auto", "q", "s");
      assertAll(
          () -> assertFalse(f.resolver.decisionFor("other", "q").isClassified()),
          () -> assertFalse(f.resolver.decisionFor("s", "different").isClassified()),
          () -> assertFalse(f.resolver.decisionFor(null, "q").isClassified()),
          () -> assertEquals(1, f.resolver.rememberedCount()));
    }

    @Test
    @DisplayName("a session named \"null\" is a session like any other, not a missing one")
    void aSessionNamedNull() {
      f.decides("q", "fast").build();
      f.resolver.streamingCategory("auto", "q", "null");
      assertEquals(1, f.resolver.rememberedCount());
      f.resolver.forget(null);
      assertEquals(1, f.resolver.rememberedCount());
      final RouteDecision sessionless = f.resolver.decisionFor(null, "q");
      assertAll(
          () -> assertNull(sessionless.sessionId()),
          () -> assertFalse(sessionless.isClassified()),
          () -> assertEquals(1, f.resolver.rememberedCount()));
    }

    @Test
    @DisplayName("are still fresh exactly at the TTL, and taking one leaves other sessions' alone")
    void freshAtTheTtl() {
      AtomicLong now = new AtomicLong(1_000);
      f.decides("q", "fast").build();
      f.resolver.useClock(now::get);
      f.resolver.streamingCategory("auto", "q", "a");
      f.resolver.streamingCategory("auto", "q", "b");
      assertEquals(2, f.resolver.rememberedCount());
      now.addAndGet(RouteResolver.CACHE_TTL_MS);
      assertTrue(f.resolver.decisionFor("a", "q").isClassified());
      assertFalse(f.resolver.decisionFor("a", "q").isClassified());
      assertEquals(1, f.resolver.rememberedCount());
    }

    @Test
    @DisplayName("expire after the TTL, and are evicted when the next one is remembered")
    void expire() {
      AtomicLong now = new AtomicLong(1_000);
      f.decides("q", "fast").decides("r", "fast").build();
      f.resolver.useClock(now::get);
      f.resolver.streamingCategory("auto", "q", "s");
      now.addAndGet(RouteResolver.CACHE_TTL_MS + 1);
      assertFalse(f.resolver.decisionFor("s", "q").isClassified());

      f.resolver.streamingCategory("auto", "q", "s");
      now.addAndGet(RouteResolver.CACHE_TTL_MS + 1);
      f.resolver.streamingCategory("auto", "r", "s");
      assertEquals(1, f.resolver.rememberedCount());
    }

    @Test
    @DisplayName("are forgotten when the session's memory changes")
    void forgottenOnMemoryChange() {
      f.decides("q", "fast").build();
      f.resolver.streamingCategory("auto", "q", "s");
      f.resolver.streamingCategory("auto", "q", "t");
      f.service.routing().useClientHistory("s", List.of());
      assertEquals(1, f.resolver.rememberedCount());
      f.resolver.forget("t");
      f.resolver.forget(null);
      assertEquals(0, f.resolver.rememberedCount());
    }
  }
}
