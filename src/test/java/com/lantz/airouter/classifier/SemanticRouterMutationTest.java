package com.lantz.airouter.classifier;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

/**
 * Exact scores at the bars, ties, the cache bound and the tool log line of {@link SemanticRouter}.
 * Every text's vector has one unit dimension per word it contains, so with one-word prompts each
 * example scores exactly 0 or 1 and a route's score is an exact fraction.
 */
@DisplayName("SemanticRouter edges")
class SemanticRouterMutationTest {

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

  private static final PromptClassifier.Decision KEYWORD =
      new PromptClassifier.Decision("review", "review signal", false);
  private static final PromptClassifier.Decision DEFAULT =
      new PromptClassifier.Decision("brainiac", "no signal matched (default)", true);
  private static final SemanticRouter.Bar TOOL_BAR = new SemanticRouter.Bar(0.5, 0.3);

  private final WordModel model = new WordModel();
  private final Logger logger = (Logger) LoggerFactory.getLogger(SemanticRouter.class);
  private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
  private Level level;

  @BeforeEach
  void attach() {
    level = logger.getLevel();
    logger.setLevel(Level.INFO);
    logs.start();
    logger.addAppender(logs);
  }

  @AfterEach
  void detach() {
    logger.detachAppender(logs);
    logger.setLevel(level);
  }

  private SemanticRouter router(
      final double minScore, final double margin, final int topK, final String... pairs) {
    final List<String[]> examples =
        java.util.stream.IntStream.range(0, pairs.length / 2)
            .mapToObj(i -> new String[] {pairs[2 * i], pairs[2 * i + 1]})
            .toList();
    return new SemanticRouter(
        model, examples, new SemanticRouter.Bar(minScore, margin), TOOL_BAR, topK);
  }

  @Test
  @DisplayName("a bar passes at exactly its score and margin")
  void barEdges() {
    final SemanticRouter.Bar bar = new SemanticRouter.Bar(0.5, 0.25);
    assertAll(
        () -> assertTrue(bar.passes(new SemanticRouter.Match("a", 0.5, "b", 0.25))),
        () -> assertFalse(bar.passes(new SemanticRouter.Match("a", 0.5, "b", 0.375))),
        () -> assertFalse(bar.passes(new SemanticRouter.Match("a", 0.375, "b", 0.0))));
  }

  @Test
  @DisplayName("a route is confident at exactly the minimum score and margin, not below")
  void confidentEdges() {
    // "alpha": fast 0.5 (one of its two closest examples), code 0.
    final String[] examples = {"fast", "alpha", "fast", "beta", "code", "gamma", "code", "delta"};
    final PromptClassifier.Decision at = router(0.5, 0.5, 2, examples).decide("alpha", KEYWORD);
    final PromptClassifier.Decision below =
        router(0.75, 0.25, 2, examples).decide("alpha", KEYWORD);
    assertAll(
        () -> assertEquals("fast", at.category()),
        () -> assertTrue(at.reason().startsWith("semantic route=fast")),
        () -> assertEquals("review", below.category(), "score under the minimum"));
  }

  @Test
  @DisplayName("a knowledge tie goes to the probe at exactly the minimum score, not below")
  void knowledgeTieEdges() {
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
  @DisplayName("the leader beats the keyword default only at or over the minimum score")
  void leaderOverDefaultEdges() {
    // "alpha": fast 1.0, code 0.5; the margin 0.5 is under the bar's 0.75.
    final String[] examples = {
      "fast", "alpha", "fast", "alpha x", "code", "alpha", "code", "gamma"
    };
    final PromptClassifier.Decision at = router(1.0, 0.75, 2, examples).decide("alpha", DEFAULT);
    final PromptClassifier.Decision kept = router(1.0, 0.75, 2, examples).decide("alpha", KEYWORD);
    final PromptClassifier.Decision below = router(1.5, 0.75, 2, examples).decide("alpha", DEFAULT);
    assertAll(
        () -> assertEquals("fast", at.category()),
        () -> assertFalse(at.fallback()),
        () -> assertEquals("review", kept.category(), "only over a keyword default"),
        () -> assertEquals("brainiac", below.category()),
        () -> assertTrue(below.fallback()));
  }

  @Test
  @DisplayName("a route's score averages its best examples, whatever their order")
  void topKOfSorted() {
    final SemanticRouter r =
        router(0.2, 0.08, 2, "fast", "beta", "fast", "alpha", "fast", "alpha one", "code", "gamma");
    assertEquals(1.0, r.scores("alpha").get("fast"), 1e-9);
  }

  @Test
  @DisplayName("the cache holds exactly CACHE_SIZE texts")
  void cacheHoldsCacheSize() {
    final SemanticRouter r = router(0.2, 0.08, 1, "fast", "alpha", "code", "gamma");
    r.match("alpha", false);
    for (int i = 1; i < SemanticRouter.CACHE_SIZE; i++) r.match("beta " + i, false);
    final int before = model.embedded.get();
    r.match("alpha", false);
    assertEquals(before, model.embedded.get(), "still cached");
  }

  @Test
  @DisplayName("ties: the first of equal scores leads, the next equal one is the runner-up")
  void ties() {
    final SemanticRouter r =
        router(
            0.2, 0.08, 1, "fast", "alpha", "probe", "alpha", "rag", "alpha", "code", "beta", "plan",
            "beta", "review", "beta");
    for (final String text : List.of("alpha", "beta", "gamma")) {
      final Map<String, Double> scores = r.scores(text);
      String best = null;
      String second = null;
      double bestScore = Double.NEGATIVE_INFINITY;
      double secondScore = Double.NEGATIVE_INFINITY;
      for (final Map.Entry<String, Double> e : scores.entrySet()) {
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

  private List<String> messages() {
    return logs.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
  }

  @Test
  @DisplayName("the tool line logs why, and only for a tool route or a keyword match")
  void toolLog() {
    final SemanticRouter r =
        router(
            0.2,
            0.08,
            2,
            "fast",
            "alpha",
            "fast",
            "alpha one",
            "probe",
            "beta",
            "code",
            "gamma",
            "brainiac",
            "eps",
            "tool:web_search",
            "delta");
    final SemanticRouter below =
        new SemanticRouter(
            model,
            List.of(
                new String[] {"fast", "alpha"},
                new String[] {"fast", "alpha one"},
                new String[] {"tool:web_search", "delta"},
                new String[] {"tool:web_search", "delta alpha"}),
            new SemanticRouter.Bar(0.2, 0.08),
            TOOL_BAR,
            2);
    logs.list.clear();
    r.tool("gamma", null);
    r.tool("zzz", null);
    assertEquals(List.of(), messages(), "no tool route, no keyword: nothing to log");
    r.tool("delta", null);
    r.tool("gamma", "web_search");
    r.tool("zzz", "fetch_page");
    below.tool("delta alpha", null);
    final List<String> lines = messages();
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
  @DisplayName("construction logs how long embedding the examples took")
  void constructionTime() {
    logs.list.clear();
    router(0.2, 0.08, 1, "fast", "alpha", "code", "gamma");
    final Object[] args = logs.list.get(0).getArgumentArray();
    final long ms = (Long) args[2];
    assertTrue(ms >= 0 && ms < 60_000, () -> "took " + ms + "ms");
  }
}
