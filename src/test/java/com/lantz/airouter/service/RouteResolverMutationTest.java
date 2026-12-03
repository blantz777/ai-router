package com.lantz.airouter.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.returnsFirstArg;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.lantz.airouter.classifier.PromptClassifier;
import com.lantz.airouter.classifier.SemanticRouter;
import com.lantz.airouter.rag.RagProbe;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/** {@link RouteResolver} over mocked classifier, probe, memory, tools and rewriter. */
@DisplayName("RouteResolver (mocked collaborators)")
class RouteResolverMutationTest {

  private static final String NEWS = "What's new in this week's Java news?";

  private final PromptClassifier classifier = mock(PromptClassifier.class);
  private final RagProbe probe = mock(RagProbe.class);
  private final ConversationMemoryService memory = mock(ConversationMemoryService.class);
  private final KeywordToolDispatcher tools = mock(KeywordToolDispatcher.class);
  private final SemanticRouter semantic = mock(SemanticRouter.class);
  private final SearchRewriter rewriter = mock(SearchRewriter.class);
  private final AtomicInteger rewriteStarts = new AtomicInteger();
  private final SearchRewrite rewrite =
      new SearchRewrite(
          () -> {
            rewriteStarts.incrementAndGet();
            return CompletableFuture.completedFuture((String) null);
          },
          1_000,
          System::currentTimeMillis);

  private static PromptClassifier.Decision verdict(final String category, final boolean fallback) {
    return new PromptClassifier.Decision(category, "test", fallback);
  }

  @BeforeEach
  void stubs() {
    when(classifier.decide(anyString())).thenReturn(verdict("fast", false));
    when(classifier.announce(any())).then(returnsFirstArg());
    when(memory.routingText(anyString(), any(), anyBoolean())).then(returnsFirstArg());
    when(memory.searchText(anyString(), any(), anyString())).then(returnsFirstArg());
    when(rewriter.rewrite(anyString(), any())).thenReturn(rewrite);
  }

  private RouteResolver resolver() {
    final RouteResolver r = new RouteResolver(classifier, probe, memory, tools, null);
    r.setSearchRewriter(rewriter);
    return r;
  }

  /** A resolved, unclassified decision with the given texts and keyword verdict. */
  private RouteDecision decision(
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
            false)
        .withRewrite(rewrite);
  }

  @Nested
  @DisplayName("resolve: tools")
  class Tools {

    @Test
    @DisplayName("with a session, a context tool and a confirmation reply are looked up")
    void contextTool() {
      when(tools.findToolInContext("yes", "s")).thenReturn("image_edit");
      when(tools.isConfirmationReply("yes", "s")).thenReturn(true);
      final RouteDecision d = resolver().resolve("yes", "auto", "s");
      assertEquals("image_edit", d.contextTool());
      assertTrue(d.confirmationReply());
      resolver().resolve("yes", "auto", null);
      verify(tools, never()).findToolInContext(anyString(), isNull());
      verify(tools, never()).isConfirmationReply(anyString(), isNull());
    }

    @Test
    @DisplayName("a direct tool match skips the context tool")
    void directToolSkipsContext() {
      when(tools.findTool("weather in Paris")).thenReturn("weather");
      when(tools.findToolInContext(anyString(), anyString())).thenReturn("image_edit");
      final RouteDecision d = resolver().resolve("weather in Paris", "auto", "s");
      assertEquals("weather", d.directTool());
      assertNull(d.contextTool());
    }

    @Test
    @DisplayName("the semantic router's confident non-tool skips the context tool")
    void confidentNonTool() {
      when(semantic.tool(anyString(), any())).thenReturn(new SemanticRouter.ToolChoice(null, true));
      when(tools.findToolInContext(anyString(), anyString())).thenReturn("image_edit");
      final RouteResolver r = new RouteResolver(classifier, probe, memory, tools, semantic);
      assertNull(r.resolve("what is a monad", "auto", "s").contextTool());
    }
  }

  @Nested
  @DisplayName("resolve: the rewrite lane")
  class RewriteLane {

    @Test
    @DisplayName("an eligible request gets the rewrite; auto, rag, brainiac, plan and no alias")
    void eligible() {
      final RouteResolver r = resolver();
      for (final String hint : new String[] {null, "auto", "rag", "brainiac", "planner"}) {
        assertSame(rewrite, r.resolve("and 28?", hint, "s").rewrite(), String.valueOf(hint));
      }
    }

    @Test
    @DisplayName("no rewrite without a session, for a scorer, a tool, a confirmation or code")
    void notEligible() {
      final RouteResolver r = resolver();
      assertSame(SearchRewrite.NONE, r.resolve("and 28?", "auto", null).rewrite());
      assertSame(SearchRewrite.NONE, r.resolve("and 28?", "auto", "s:scorer").rewrite());
      assertSame(SearchRewrite.NONE, r.resolve("and 28?", "coder", "s").rewrite());
      assertSame(SearchRewrite.NONE, r.resolve("and 28?", "fast", "s").rewrite());
      when(tools.findTool("weather?")).thenReturn("weather");
      assertSame(SearchRewrite.NONE, r.resolve("weather?", "auto", "s").rewrite());
      when(tools.findToolInContext("that one", "s")).thenReturn("image_edit");
      assertSame(SearchRewrite.NONE, r.resolve("that one", "auto", "s").rewrite());
      when(tools.isConfirmationReply("yes", "s")).thenReturn(true);
      assertSame(SearchRewrite.NONE, r.resolve("yes", "auto", "s").rewrite());
      verify(rewriter, never()).rewrite(eq("weather?"), any());
    }

    @Test
    @DisplayName("without a rewriter nothing is rewritten")
    void noRewriter() {
      assertSame(
          SearchRewrite.NONE,
          new RouteResolver(classifier, probe, memory, tools).resolve("q", "auto", "s").rewrite());
    }
  }

  @Nested
  @DisplayName("resolve: news questions")
  class News {

    @BeforeEach
    void recentItems() {
      when(tools.findTool(anyString())).thenReturn("web_search");
      when(probe.hasRecentDocuments(anyString(), any())).thenReturn(true);
    }

    @Test
    @DisplayName("auto, web_search, time words, recent items: answered from the knowledge base")
    void recent() {
      final RouteDecision d = resolver().resolve(NEWS, "auto", "s");
      assertNull(d.directTool());
      assertNotNull(d.publishedSince());
      verify(tools, never()).findToolInContext(anyString(), anyString());
    }

    @Test
    @DisplayName("another alias, another tool, an explicit web ask or no time words keep it")
    void kept() {
      final RouteResolver r = resolver();
      assertEquals("web_search", r.resolve(NEWS, "fast", "s").directTool());
      assertEquals("web_search", r.resolve(NEWS, null, "s").directTool());
      assertEquals(
          "web_search",
          r.resolve("Search the web for this week's Java news", "auto", "s").directTool());
      assertEquals(
          "web_search", r.resolve("Who is the current CEO of Intel?", "auto", "s").directTool());
      verify(probe, never()).hasRecentDocuments(eq("Who is the current CEO of Intel?"), any());
      assertEquals(
          "web_search",
          new RouteResolver(classifier, null, memory, tools)
              .resolve(NEWS, "auto", "s")
              .directTool());
      when(tools.findTool(NEWS)).thenReturn("weather");
      assertNull(r.resolve(NEWS, "auto", "s").publishedSince());
    }
  }

  @Nested
  @DisplayName("classified")
  class Classified {

    @Test
    @DisplayName("a joined follow-up with a signal keeps it, even when short")
    void joinedSignalKept() {
      when(classifier.decide("prev question\nand go?")).thenReturn(verdict("code", false));
      when(classifier.decide("prev question")).thenReturn(verdict("plan", false));
      final RouteDecision d =
          decision("and go?", "prev question\nand go?", "and go?", verdict("fast", true));
      assertEquals("code", resolver().classified(d).category());
    }

    @Test
    @DisplayName("a short unmatched follow-up takes its previous question's route")
    void shortFollowUp() {
      when(classifier.decide("Is Java fast?\nHow about Python?"))
          .thenReturn(verdict("brainiac", true));
      when(classifier.decide("Is Java fast?")).thenReturn(verdict("code", false));
      final RouteDecision d =
          decision(
              "How about Python?",
              "Is Java fast?\nHow about Python?",
              "How about Python?",
              verdict("brainiac", true));
      assertEquals("code", resolver().classified(d).category());
    }

    @Test
    @DisplayName("six words, or a joined text not ending in the message: the default stays")
    void longOrOddFollowUp() {
      final String six = "one two three four five six";
      when(classifier.decide("Is Java fast?\n" + six)).thenReturn(verdict("brainiac", true));
      when(classifier.decide("Is Java fast?")).thenReturn(verdict("code", false));
      final RouteResolver r = resolver();
      assertEquals(
          "brainiac",
          r.classified(decision(six, "Is Java fast?\n" + six, six, verdict("brainiac", true)))
              .category());
      when(classifier.decide("Is Java fast?\nfive words or so"))
          .thenReturn(verdict("brainiac", true));
      assertEquals(
          "brainiac",
          r.classified(
                  decision(
                      "or so",
                      "Is Java fast?\nfive words or so",
                      "or so",
                      verdict("brainiac", true)))
              .category());
    }

    @Test
    @DisplayName("a previous question that matched nothing either keeps the default")
    void previousUnmatched() {
      when(classifier.decide("old\nnew one")).thenReturn(verdict("brainiac", true));
      when(classifier.decide("old")).thenReturn(verdict("code", true));
      assertEquals(
          "brainiac",
          resolver()
              .classified(decision("new one", "old\nnew one", "new one", verdict("brainiac", true)))
              .category());
    }

    @Test
    @DisplayName("a joined probe searches the follow-up text; a fresh one the typed prompt")
    void probeText() {
      when(classifier.decide("prev\nwhat about it")).thenReturn(verdict("probe", false));
      when(probe.hasRelevantDocuments("FOLLOW UP SEARCH")).thenReturn(true);
      final RouteResolver r = resolver();
      assertEquals(
          "rag",
          r.classified(
                  decision(
                      "what about it",
                      "prev\nwhat about it",
                      "FOLLOW UP SEARCH",
                      verdict("fast", true)))
              .category());
      when(probe.hasRelevantDocuments("typed prompt")).thenReturn(true);
      assertEquals(
          "rag",
          r.classified(decision("typed prompt", "typed prompt", "OTHER", verdict("probe", false)))
              .category());
      verify(probe, never()).hasRelevantDocuments("OTHER");
    }

    @Test
    @DisplayName("searching routes start the rewrite; others don't")
    void rewriteStarted() {
      final RouteResolver r = resolver();
      r.classified(decision("write code", "write code", "write code", verdict("code", false)));
      assertEquals(0, rewriteStarts.get());
      r.classified(decision("a plan", "a plan", "a plan", verdict("plan", false)));
      assertEquals(1, rewriteStarts.get());
    }

    @Test
    @DisplayName("only a joined, unmatched brainiac default is probed")
    void brainiacProbe() {
      when(probe.hasRelevantDocuments(anyString())).thenReturn(true);
      final RouteResolver r = resolver();
      // Fresh brainiac default: not probed.
      assertEquals(
          "brainiac",
          r.classified(decision("deep q", "deep q", "deep q", verdict("brainiac", true)))
              .category());
      // Joined brainiac with a signal: not probed.
      when(classifier.decide("prev words here\nmore please now go"))
          .thenReturn(verdict("brainiac", false));
      assertEquals(
          "brainiac",
          r.classified(
                  decision(
                      "more please now go",
                      "prev words here\nmore please now go",
                      "s",
                      verdict("brainiac", false)))
              .category());
      // Joined code default: not probed.
      when(classifier.decide("prev words here\nand this other thing right now"))
          .thenReturn(verdict("code", true));
      assertEquals(
          "code",
          r.classified(
                  decision(
                      "and this other thing right now",
                      "prev words here\nand this other thing right now",
                      "s",
                      verdict("code", true)))
              .category());
      verify(probe, never()).hasRelevantDocuments(anyString());
    }

    @Test
    @DisplayName("the probe tries the rewrite only when there is one, and needs it to match")
    void probeRewrite() {
      final RouteResolver r = resolver();
      // No rewrite: the probe is never asked about null.
      assertEquals(
          "fast",
          r.classified(decision("fact?", "fact?", "fact?", verdict("probe", false))).category());
      verify(probe, never()).hasRelevantDocuments(isNull());
      // A rewrite that matches nothing: fast.
      final SearchRewrite second =
          new SearchRewrite(
              () -> CompletableFuture.completedFuture("JDK 28 features"),
              1_000,
              System::currentTimeMillis);
      final RouteDecision d =
          decision("fact?", "fact?", "fact?", verdict("probe", false)).withRewrite(second);
      assertEquals("fast", r.classified(d).category());
      verify(probe).hasRelevantDocuments("JDK 28 features");
    }
  }

  @Nested
  @DisplayName("remembered streaming decisions")
  class Remembered {

    @Test
    @DisplayName("a session named \"null\" is not a missing session")
    void nullNamedSession() {
      final RouteResolver r = resolver();
      r.streamingCategory("auto", "q", "null");
      assertEquals(1, r.rememberedCount());
      r.forget(null);
      assertEquals(1, r.rememberedCount());
      assertNull(r.decisionFor(null, "q").sessionId());
      assertEquals(1, r.rememberedCount());
    }

    @Test
    @DisplayName("fresh entries of other sessions stay; one exactly at the TTL is still fresh")
    void freshness() {
      final AtomicLong now = new AtomicLong(1_000);
      final RouteResolver r = resolver();
      r.useClock(now::get);
      r.streamingCategory("auto", "q", "a");
      r.streamingCategory("auto", "q", "b");
      assertEquals(2, r.rememberedCount());
      now.addAndGet(RouteResolver.CACHE_TTL_MS);
      assertTrue(r.decisionFor("a", "q").isClassified());
      assertFalse(r.decisionFor("a", "q").isClassified());
    }
  }
}
