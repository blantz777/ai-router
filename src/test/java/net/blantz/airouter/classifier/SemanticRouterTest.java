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
package net.blantz.airouter.classifier;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.output.Response;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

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

  /**
   * A router over {@code route, example, route, example…}. With one-word prompts each example
   * scores exactly 0 or 1, so a route's score is an exact fraction and a bar can be met exactly.
   */
  private SemanticRouter router(
      final double minScore, final double margin, final int topK, final String... pairs) {
    final List<String[]> examples =
        IntStream.range(0, pairs.length / 2)
            .mapToObj(i -> new String[] {pairs[2 * i], pairs[2 * i + 1]})
            .toList();
    return new SemanticRouter(
        model, examples, new SemanticRouter.Bar(minScore, margin), TOOL_BAR, topK);
  }

  /** A tool route that leads "delta alpha" by enough for a route, not for a tool. */
  private SemanticRouter toolJustAhead() {
    return new SemanticRouter(
        model,
        List.of(
            new String[] {"fast", "alpha"},
            new String[] {"fast", "alpha one"},
            new String[] {"tool:web_search", "delta"},
            new String[] {"tool:web_search", "delta alpha"}),
        ROUTE_BAR,
        TOOL_BAR,
        2);
  }

  /** What the router logs while {@code action} runs. */
  private static List<ILoggingEvent> logged(final Runnable action) {
    final Logger logger = (Logger) LoggerFactory.getLogger(SemanticRouter.class);
    final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    final Level level = logger.getLevel();
    logger.setLevel(Level.INFO);
    logs.start();
    logger.addAppender(logs);
    try {
      action.run();
    } finally {
      logger.detachAppender(logs);
      logger.setLevel(level);
    }
    return logs.list;
  }

  @Test
  @DisplayName("a bar passes at exactly its score and margin")
  void barPassesAtExactlyItsScoreAndMargin() {
    final SemanticRouter.Bar bar = new SemanticRouter.Bar(0.5, 0.25);
    assertAll(
        () -> assertTrue(bar.passes(new SemanticRouter.Match("a", 0.5, "b", 0.25))),
        () -> assertFalse(bar.passes(new SemanticRouter.Match("a", 0.5, "b", 0.375))),
        () -> assertFalse(bar.passes(new SemanticRouter.Match("a", 0.375, "b", 0.0))));
  }

  @Test
  @DisplayName(
      "a confident route wins over the keyword decision: at exactly the minimum score and margin,"
          + " not below")
  void confident() {
    PromptClassifier.Decision d = router().decide("gamma", KEYWORD);
    // "alpha": fast 0.5 (one of its two closest examples), code 0.
    final String[] examples = {"fast", "alpha", "fast", "beta", "code", "gamma", "code", "delta"};
    final PromptClassifier.Decision at = router(0.5, 0.5, 2, examples).decide("alpha", KEYWORD);
    final PromptClassifier.Decision below =
        router(0.75, 0.25, 2, examples).decide("alpha", KEYWORD);
    assertAll(
        () -> assertEquals("code", d.category()),
        () -> assertFalse(d.fallback()),
        () -> assertTrue(d.reason().startsWith("semantic route=code")),
        () -> assertEquals("fast", at.category()),
        () -> assertTrue(at.reason().startsWith("semantic route=fast")),
        () -> assertEquals("review", below.category(), "score under the minimum"));
  }

  @Test
  @DisplayName(
      "a tie between knowledge routes goes to the probe, at exactly the minimum score, not below")
  void knowledgeTie() {
    assertEquals("probe", router().decide("alpha beta", KEYWORD).category());
    // "alpha": fast 0.5, probe 0.5, code 0.
    final String[] examples = {
      "fast", "alpha", "fast", "beta", "probe", "alpha", "probe", "gamma", "code", "delta", "code",
      "eps"
    };
    assertAll(
        () ->
            assertEquals(
                "probe", router(0.5, 0.25, 2, examples).decide("alpha", KEYWORD).category()),
        () ->
            assertEquals(
                "review", router(0.75, 0.25, 2, examples).decide("alpha", KEYWORD).category()));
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
  @DisplayName(
      "the leader beats the keyword default only at or over the minimum score: a prompt like no"
          + " example keeps even the default")
  void belowMin() {
    PromptClassifier.Decision d = router().decide("zzz", DEFAULT);
    // "alpha": fast 1.0, code 0.5; the margin 0.5 is under the bar's 0.75.
    final String[] examples = {
      "fast", "alpha", "fast", "alpha x", "code", "alpha", "code", "gamma"
    };
    final PromptClassifier.Decision at = router(1.0, 0.75, 2, examples).decide("alpha", DEFAULT);
    final PromptClassifier.Decision kept = router(1.0, 0.75, 2, examples).decide("alpha", KEYWORD);
    final PromptClassifier.Decision below = router(1.5, 0.75, 2, examples).decide("alpha", DEFAULT);
    assertAll(
        () -> assertEquals("brainiac", d.category()),
        () -> assertTrue(d.fallback()),
        () -> assertEquals("fast", at.category()),
        () -> assertFalse(at.fallback()),
        () -> assertEquals("review", kept.category(), "only over a keyword default"),
        () -> assertEquals("brainiac", below.category()),
        () -> assertTrue(below.fallback()));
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
    SemanticRouter r = toolJustAhead();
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

  /**
   * For the prompt "delta", top-k 4: the weather tool scores 1, {@code heldBy} 0.75 (so the tool
   * bar's margin of 0.5 is missed) and web search {@code webSearch} quarters.
   */
  private SemanticRouter heldBack(
      final String heldBy, final int webSearch, final SemanticRouter.Bar toolBar) {
    final List<String[]> examples = new java.util.ArrayList<>();
    for (int i = 0; i < 4; i++) {
      examples.add(new String[] {heldBy, i < 3 ? "delta" : "alpha"});
      examples.add(new String[] {"tool:web_search", i < webSearch ? "delta" : "alpha"});
      examples.add(new String[] {"tool:get_weather_forecast", "delta"});
    }
    return new SemanticRouter(model, examples, ROUTE_BAR, toolBar, 4);
  }

  @Test
  @DisplayName("a leader that is no tool never stands in for the keyword's tool")
  void aRouteThatIsNoToolIsNotATool() {
    // "delta", top-k 4: probe scores 1, fast 0.75 and web search 0.5: everything a tool route
    // would need to beat the keyword's tool, but the leader is a route.
    final List<String[]> examples = new java.util.ArrayList<>();
    for (int i = 0; i < 4; i++) {
      examples.add(new String[] {"probe", "delta"});
      examples.add(new String[] {"fast", i < 3 ? "delta" : "alpha"});
      examples.add(new String[] {"tool:web_search", i < 2 ? "delta" : "alpha"});
    }
    final SemanticRouter r =
        new SemanticRouter(model, examples, ROUTE_BAR, new SemanticRouter.Bar(1.0, 0.5), 4);
    final SemanticRouter.Match m = r.match("delta", true);
    assertAll(
        () -> assertEquals("probe", m.route()),
        () -> assertEquals("fast", m.runnerUp()),
        () ->
            assertEquals(new SemanticRouter.ToolChoice(null, true), r.tool("delta", "web_search")));
  }

  @Test
  @DisplayName(
      "a tool route held back by small talk beats the keyword's tool by the tool margin over it")
  void toolRouteOverTheKeywordsTool() {
    final SemanticRouter.Bar bar = new SemanticRouter.Bar(1.0, 0.5);
    final SemanticRouter.ToolChoice weather =
        new SemanticRouter.ToolChoice("get_weather_forecast", false);
    final SemanticRouter.ToolChoice search = new SemanticRouter.ToolChoice("web_search", false);
    final SemanticRouter r = heldBack("fast", 2, bar);
    final SemanticRouter.Match m = r.match("delta", true);
    assertAll(
        () -> assertEquals("tool:get_weather_forecast", m.route()),
        () -> assertEquals("fast", m.runnerUp()),
        () -> assertEquals(0.25, m.margin()),
        // Exactly the bar's score, exactly its margin over web search's 0.5.
        () -> assertEquals(weather, r.tool("delta", "web_search")),
        // The keyword's tool is too close (0.75).
        () -> assertEquals(search, heldBack("fast", 3, bar).tool("delta", "web_search")),
        // Held back by a factual route, not small talk.
        () -> assertEquals(search, heldBack("probe", 2, bar).tool("delta", "web_search")),
        // Under the tool bar's score.
        () ->
            assertEquals(
                search,
                heldBack("fast", 2, new SemanticRouter.Bar(1.25, 0.5)).tool("delta", "web_search")),
        // A keyword tool with no route of its own is kept, and no keyword means no tool.
        () ->
            assertEquals(
                new SemanticRouter.ToolChoice("fetch_page", false), r.tool("delta", "fetch_page")),
        () -> assertEquals(new SemanticRouter.ToolChoice(null, false), r.tool("delta", null)));
    final List<String> lines =
        logged(() -> r.tool("delta", "web_search")).stream()
            .map(ILoggingEvent::getFormattedMessage)
            .toList();
    assertEquals(1, lines.size(), lines::toString);
    assertTrue(lines.get(0).endsWith("(tool route over the keyword's tool)"), lines.get(0));
    assertTrue(lines.get(0).contains("→ get_weather_forecast"), lines.get(0));
  }

  @Test
  @DisplayName("the tool choice is logged with its reason, and only for a tool route or a keyword")
  void theToolChoiceIsLoggedWithItsReason() {
    final SemanticRouter r = router();
    final SemanticRouter below = toolJustAhead();
    assertEquals(
        List.of(),
        logged(
            () -> {
              r.tool("gamma", null);
              r.tool("zzz", null);
            }),
        "no tool route, no keyword: nothing to log");
    final List<String> lines =
        logged(
                () -> {
                  r.tool("delta", null);
                  r.tool("gamma", "web_search");
                  r.tool("zzz", "fetch_page");
                  below.tool("delta alpha", null);
                })
            .stream()
            .map(ILoggingEvent::getFormattedMessage)
            .toList();
    assertAll(
        () -> assertEquals(4, lines.size(), lines::toString),
        () -> assertTrue(lines.get(0).endsWith("(tool route)"), lines.get(0)),
        () -> assertTrue(lines.get(1).endsWith("(not a tool, keyword dropped)"), lines.get(1)),
        () -> assertTrue(lines.get(2).endsWith("(unsure, keyword kept)"), lines.get(2)),
        () ->
            assertTrue(
                lines.get(3).endsWith("(tool route below the tool bar, keyword kept)"),
                lines.get(3)));
  }

  @Test
  @DisplayName("a prompt whose embedding is all zeros scores 0 against every route, not NaN")
  void aZeroVectorScoresZero() {
    final SemanticRouter.Match m = router().match("zzz", true);
    assertAll(
        () -> assertNotNull(m.route(), "NaN scores would lead nothing"),
        () -> assertEquals(0.0, m.score()),
        () -> assertEquals(0.0, m.runnerUpScore()));
  }

  @Test
  @DisplayName("of equal scores the first leads and the next is the runner-up")
  void ofEqualScoresTheFirstLeads() {
    final SemanticRouter r =
        router(
            0.2, 0.08, 1, "fast", "alpha", "probe", "alpha", "rag", "alpha", "code", "beta", "plan",
            "beta", "review", "beta");
    for (final String text : List.of("alpha", "beta", "gamma")) {
      // The leader and runner-up, read off the scores in their order: a later equal score
      // replaces neither.
      String best = null;
      String second = null;
      double bestScore = Double.NEGATIVE_INFINITY;
      double secondScore = Double.NEGATIVE_INFINITY;
      for (final Map.Entry<String, Double> e : r.scores(text).entrySet()) {
        if (e.getValue() > bestScore) {
          second = best;
          secondScore = bestScore;
          best = e.getKey();
          bestScore = e.getValue();
        } else if (e.getValue() > secondScore) {
          second = e.getKey();
          secondScore = e.getValue();
        }
      }
      final SemanticRouter.Match m = r.match(text, false);
      assertEquals(best, m.route(), text);
      assertEquals(second, m.runnerUp(), text);
    }
  }

  @Test
  @DisplayName(
      "match ranks routes, leaves tools out on request, and averages the best top-k examples")
  void match() {
    SemanticRouter r = router();
    // The two best of three examples, whatever order they were given in.
    final SemanticRouter unsorted =
        router(0.2, 0.08, 2, "fast", "beta", "fast", "alpha", "fast", "alpha one", "code", "gamma");
    assertEquals(1.0, unsorted.scores("alpha").get("fast"), 1e-9);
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

    // Exactly CACHE_SIZE texts are held: the first is still there when the cache is full.
    final SemanticRouter full = router(0.2, 0.08, 1, "fast", "alpha", "code", "gamma");
    full.match("alpha", false);
    for (int i = 1; i < SemanticRouter.CACHE_SIZE; i++) full.match("beta " + i, false);
    final int filled = model.embedded.get();
    full.match("alpha", false);
    assertEquals(filled, model.embedded.get(), "still cached");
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
  @DisplayName("construction logs how long embedding the examples took")
  void constructionLogsHowLongEmbeddingTook() {
    final List<ILoggingEvent> logs =
        logged(() -> router(0.2, 0.08, 1, "fast", "alpha", "code", "gamma"));
    final long ms = (Long) logs.get(0).getArgumentArray()[2];
    assertTrue(ms >= 0 && ms < 60_000, () -> "took " + ms + "ms");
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
