package com.lantz.airouter.classifier;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.output.Response;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("SemanticRouter")
class SemanticRouterTest {

  /** One dimension per word; a text's vector counts the words it contains. */
  private static final List<String> WORDS = List.of("alpha", "beta", "gamma", "delta", "eps");

  private static final class WordModel implements EmbeddingModel {
    final AtomicInteger embedded = new AtomicInteger();

    @Override
    public Response<List<Embedding>> embedAll(final List<TextSegment> segments) {
      embedded.addAndGet(segments.size());
      return Response.from(segments.stream().map(s -> vector(s.text())).toList());
    }

    private static Embedding vector(final String text) {
      final float[] v = new float[WORDS.size()];
      for (int i = 0; i < WORDS.size(); i++) if (text.contains(WORDS.get(i))) v[i] = 1;
      return Embedding.from(v);
    }
  }

  private final WordModel model = new WordModel();

  private static final List<String[]> EXAMPLES =
      List.of(
          new String[] {"fast", "alpha"},
          new String[] {"fast", "alpha one"},
          new String[] {"probe", "beta"},
          new String[] {"code", "gamma"},
          new String[] {"brainiac", "eps"},
          new String[] {"tool:web_search", "delta"});

  private static final PromptClassifier.Decision KEYWORD =
      new PromptClassifier.Decision("review", "review signal", false);
  private static final PromptClassifier.Decision DEFAULT =
      new PromptClassifier.Decision("brainiac", "no signal matched (default)", true);

  private static final SemanticRouter.Bar ROUTE_BAR = new SemanticRouter.Bar(0.2, 0.08);
  private static final SemanticRouter.Bar TOOL_BAR = new SemanticRouter.Bar(0.5, 0.3);

  private SemanticRouter router() {
    return new SemanticRouter(model, EXAMPLES, ROUTE_BAR, TOOL_BAR, 2);
  }

  @Test
  @DisplayName("a confident route wins over the keyword decision")
  void confident() {
    PromptClassifier.Decision d = router().decide("gamma", KEYWORD);
    assertAll(
        () -> assertEquals("code", d.category()),
        () -> assertFalse(d.fallback()),
        () -> assertTrue(d.reason().startsWith("semantic route=code")));
  }

  @Test
  @DisplayName("a tie between knowledge routes goes to the probe")
  void knowledgeTie() {
    assertEquals("probe", router().decide("alpha beta", KEYWORD).category());
  }

  @Test
  @DisplayName("a tie falls back to the keyword decision, or to the leader over a keyword default")
  void ties() {
    SemanticRouter r = router();
    PromptClassifier.Decision kept = r.decide("alpha gamma", KEYWORD);
    PromptClassifier.Decision leader = r.decide("alpha gamma", DEFAULT);
    assertAll(
        () -> assertEquals("review", kept.category()),
        () -> assertTrue(kept.reason().contains("→ keyword: review signal")),
        // An exact tie of fast and code: fast leads over the default, code doesn't.
        () -> assertTrue(List.of("fast", "brainiac").contains(leader.category())),
        () -> assertEquals("brainiac".equals(leader.category()), leader.fallback()));
  }

  @Test
  @DisplayName("over the keyword default, a weak review/code/plan leader keeps the default")
  void weakActionLeaderKeepsDefault() {
    final SemanticRouter.Bar strict = new SemanticRouter.Bar(0.2, 0.5);
    final SemanticRouter actionLeads =
        new SemanticRouter(
            model,
            List.of(new String[] {"code", "gamma alpha"}, new String[] {"fast", "alpha"}),
            strict,
            TOOL_BAR,
            1);
    final SemanticRouter knowledgeLeads =
        new SemanticRouter(
            model,
            List.of(new String[] {"fast", "alpha gamma"}, new String[] {"code", "gamma"}),
            strict,
            TOOL_BAR,
            1);
    final PromptClassifier.Decision kept = actionLeads.decide("alpha gamma beta", DEFAULT);
    final PromptClassifier.Decision fast = knowledgeLeads.decide("alpha gamma beta", DEFAULT);
    assertAll(
        () -> assertEquals("brainiac", kept.category()),
        () -> assertTrue(kept.fallback()),
        () -> assertTrue(kept.reason().contains("semantic fallback")),
        () -> assertEquals("fast", fast.category()),
        () -> assertFalse(fast.fallback()),
        // A confident action route still wins.
        () -> assertEquals("code", actionLeads.decide("gamma", DEFAULT).category()));
  }

  @Test
  @DisplayName("a prompt like no example (score below min) keeps even the keyword default")
  void belowMin() {
    PromptClassifier.Decision d = router().decide("zzz", DEFAULT);
    assertAll(() -> assertEquals("brainiac", d.category()), () -> assertTrue(d.fallback()));
  }

  @Test
  @DisplayName("a blank or null text is left to the keyword decision")
  void blank() {
    SemanticRouter r = router();
    assertAll(
        () -> assertSame(KEYWORD, r.decide(" ", KEYWORD)),
        () -> assertSame(KEYWORD, r.decide(null, KEYWORD)));
  }

  @Test
  @DisplayName("tool choice: tool route, dropped keyword, not a tool, unsure, blank")
  void tool() {
    SemanticRouter r = router();
    assertAll(
        () ->
            assertEquals(new SemanticRouter.ToolChoice("web_search", false), r.tool("delta", null)),
        () ->
            assertEquals(new SemanticRouter.ToolChoice(null, true), r.tool("gamma", "web_search")),
        () -> assertEquals(new SemanticRouter.ToolChoice(null, true), r.tool("gamma", null)),
        () ->
            assertEquals(
                new SemanticRouter.ToolChoice("fetch_page", false), r.tool("zzz", "fetch_page")),
        () -> assertEquals(new SemanticRouter.ToolChoice(null, false), r.tool("zzz", null)),
        () -> assertEquals(new SemanticRouter.ToolChoice(null, false), r.tool("", null)),
        () -> assertEquals(new SemanticRouter.ToolChoice("x", false), r.tool(null, "x")),
        () ->
            assertEquals(new SemanticRouter.ToolChoice(null, false), r.tool("delta gamma", null)));
  }

  @Test
  @DisplayName(
      "a tool leader that passes the route bar but not the tool bar keeps the keyword match")
  void toolBar() {
    SemanticRouter r =
        new SemanticRouter(
            model,
            List.of(
                new String[] {"fast", "alpha"},
                new String[] {"fast", "alpha one"},
                new String[] {"tool:web_search", "delta"},
                new String[] {"tool:web_search", "delta alpha"}),
            ROUTE_BAR,
            TOOL_BAR,
            2);
    SemanticRouter.Match m = r.match("delta alpha", true);
    assertAll(
        () -> assertTrue(m.isTool()),
        () -> assertTrue(m.margin() >= 0.08 && m.margin() < 0.3, () -> "margin " + m.margin()),
        () -> assertEquals(new SemanticRouter.ToolChoice(null, false), r.tool("delta alpha", null)),
        () ->
            assertEquals(
                new SemanticRouter.ToolChoice("fetch_page", false),
                r.tool("delta alpha", "fetch_page")));
  }

  @Test
  @DisplayName("match ranks routes, leaves tools out on request, and averages the top-k examples")
  void match() {
    SemanticRouter r = router();
    SemanticRouter.Match withTools = r.match("delta", true);
    SemanticRouter.Match noTools = r.match("delta alpha", false);
    assertAll(
        () -> assertEquals("tool:web_search", withTools.route()),
        () -> assertTrue(withTools.isTool()),
        () -> assertEquals(1.0, withTools.score(), 1e-6),
        () -> assertEquals(1.0, withTools.margin(), 1e-6),
        () -> assertEquals("fast", noTools.route()),
        () -> assertFalse(noTools.isTool()),
        () -> assertEquals(Math.sqrt(0.5), noTools.score(), 1e-6));
  }

  @Test
  @DisplayName("scores are cached per text (its last MAX_CHARS) and the cache is bounded")
  void cache() {
    SemanticRouter r = router();
    int before = model.embedded.get();
    r.match("alpha", true);
    r.match("alpha", false);
    // A long text is embedded by its end, where a joined follow-up has its prompt.
    String longA = "x".repeat(SemanticRouter.MAX_CHARS) + "alpha";
    r.match(longA, true);
    r.match("different head" + longA, true);
    assertEquals(before + 2, model.embedded.get());
    for (int i = 0; i <= SemanticRouter.CACHE_SIZE; i++) r.match("beta " + i, true);
    r.match("alpha", true); // evicted, embedded again
    assertEquals(before + 2 + SemanticRouter.CACHE_SIZE + 2, model.embedded.get());
  }

  @Test
  @DisplayName("needs at least two routes; top-k is at least one")
  void construction() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new SemanticRouter(
                model,
                List.of(new String[] {"fast", "a"}, new String[] {"fast", "b"}),
                ROUTE_BAR,
                TOOL_BAR,
                1));
    SemanticRouter r = new SemanticRouter(model, EXAMPLES, ROUTE_BAR, TOOL_BAR, 0);
    assertEquals(1.0, r.match("alpha", false).score(), 1e-6);
  }

  @Test
  @DisplayName("parse skips comments and blanks, unescapes \\n, and rejects malformed lines")
  void parse() {
    List<String[]> pairs = SemanticRouter.parse("# c\n\nfast\thi\ncode\ta\\nb\n");
    assertAll(
        () -> assertEquals(2, pairs.size()),
        () -> assertArrayEquals(new String[] {"fast", "hi"}, pairs.get(0)),
        () -> assertEquals("a\nb", pairs.get(1)[1]),
        () -> assertThrows(IllegalArgumentException.class, () -> SemanticRouter.parse("fast hi")),
        () -> assertThrows(IllegalArgumentException.class, () -> SemanticRouter.parse("\thi")),
        () -> assertThrows(IllegalArgumentException.class, () -> SemanticRouter.parse("fast\t  ")));
  }

  @Test
  @DisplayName("load reads the shipped routes and fails on a missing resource")
  void load() {
    assertAll(
        () -> assertTrue(SemanticRouter.load("routing/routes.tsv").contains("tool:web_search\t")),
        () -> assertThrows(IllegalStateException.class, () -> SemanticRouter.load("nope.tsv")));
  }

  @Test
  @DisplayName("the shipped route examples cover every route with at least 20 examples")
  void shippedRoutes() {
    List<String[]> pairs = SemanticRouter.parse(SemanticRouter.load("routing/routes.tsv"));
    java.util.Map<String, Long> counts =
        pairs.stream()
            .collect(
                java.util.stream.Collectors.groupingBy(
                    p -> p[0], java.util.stream.Collectors.counting()));
    assertAll(
        () -> assertEquals(11, counts.size()),
        () ->
            assertTrue(
                counts.values().stream().allMatch(n -> n >= 20 && n <= 50), counts::toString));
  }

  @Test
  @DisplayName("an all-tool route set has no non-tool leader")
  void onlyTools() {
    SemanticRouter r =
        new SemanticRouter(
            model,
            List.of(new String[] {"tool:a", "alpha"}, new String[] {"tool:b", "beta"}),
            ROUTE_BAR,
            TOOL_BAR,
            1);
    assertNull(r.match("alpha", false).route());
  }
}
