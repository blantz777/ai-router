package com.lantz.airouter.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.lantz.airouter.TestTokenStream;
import com.lantz.airouter.classifier.FollowUp;
import com.lantz.airouter.memory.SessionMemoryStore;
import com.lantz.protocol.backend.ChatTurn;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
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

  @Nested
  @DisplayName("news questions (Ai-router#31)")
  class RecentNews {

    private static final String NEWS = "What's new in this week's Java news?";

    @Test
    @DisplayName("recent items in the knowledge base turn a web_search match into rag, dated")
    void recentItemsGoToRag() {
      f.probe().build();
      when(f.mcpTools.findMcpTool(NEWS)).thenReturn("web_search");
      when(f.ragProbe.hasRecentDocuments(eq(NEWS), any())).thenReturn(true);

      final java.time.Instant before = java.time.Instant.now().minus(java.time.Duration.ofDays(7));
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
      f.decides("Tell me something\nand another?", "brainiac", true)
          .decides("Tell me something", "brainiac", true);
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
