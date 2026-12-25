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

import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.embedding.onnx.allminilml6v2.AllMiniLmL6V2EmbeddingModel;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

/**
 * Embedding-based {@code auto} route classifier: the replacement for {@link PromptClassifier}'s
 * substring rules, on by default ({@code cluster.routing.classifier=semantic}; {@code keyword}
 * turns it off).
 *
 * <p>Each route has 20–40 example prompts in {@code routing/routes.tsv}, embedded once at startup
 * with the AllMiniLmL6V2 model the RAG pipeline already loads. A prompt (its last {@value
 * #MAX_CHARS} characters, which keeps the cost of a pasted file bounded and keeps the new prompt of
 * a follow-up joined to its previous question) is embedded once and scored against every route as
 * the mean cosine similarity of its {@code top-k} closest examples of that route. The best route is
 * taken when it scores at least {@code min-score} <em>and</em> beats the best other route by at
 * least {@code margin}; otherwise:
 *
 * <ul>
 *   <li>when the two leaders are both knowledge routes ({@code fast}, {@code probe}, {@code rag}),
 *       the prompt goes to {@code probe}: the {@link net.blantz.airouter.rag.RagProbe} is the
 *       arbiter between the knowledge base and the fast model, so a near tie between them is
 *       exactly what it is for;
 *   <li>when the keyword {@link PromptClassifier} matched no rule at all (its conservative {@code
 *       brainiac} default), the semantic leader is taken anyway if it scores at least {@code
 *       min-score}: a nearest-neighbour guess (about 68% right in leave-one-out over the examples)
 *       beats a blind default ("write a Java method that reverses a linked list" matched no code
 *       keyword and went to brainiac);
 *   <li>anything else falls back to the keyword decision.
 * </ul>
 *
 * <p>The defaults ({@code top-k} 5, {@code min-score} 0.20, {@code margin} 0.08) come from a
 * leave-one-out sweep over the route examples themselves, not from the eval set: at those values
 * about 90% of the confident decisions were right, covering 40% of the examples. A tool runs
 * something, so a false tool route is the worst mistake: the tool bar is the loosest setting at
 * which leave-one-out (with confusable negatives such as unit conversions, time zones and climate
 * explanations among the examples) sent at most one in 206 non-tool examples to a tool, where the
 * route bar sent seven. Below it a tool leader leaves the keyword match in charge.
 *
 * <p>Routes named {@code tool:<name>} are MCP tools. {@link #tool} combines them with the keyword
 * tool match: a tool route that passes the stricter tool bar ({@code tool-min-score} 0.30, {@code
 * tool-margin} 0.15) picks the tool (so "will it rain in Seattle?" reaches the weather tool, which
 * no keyword names), a confident non-tool route drops a keyword match (so "what happened at the
 * Battle of Scarif?" is not web-searched for its "what happened"), and an unconfident result keeps
 * the keyword match. One exception (Ai-router#52): a tool route that scores at least {@code
 * tool-min-score} and is held under the bar by small talk in the same prompt (the runner-up is
 * {@code fast}) picks its tool over a different keyword tool when it leads that tool's own route
 * by {@code tool-margin}, since a tool runs either way ("tell me a joke, then whether I should wear
 * a coat today" reaches the weather tool, not a web search for its "today"). Every decision is
 * logged in one INFO line.
 *
 * <p>The router never calls an LLM: {@code FastAgent.classify} was considered as a tie-breaker, but
 * a round trip to the fast model costs hundreds of milliseconds against a few for an embedding.
 */
@Component
@ConditionalOnProperty(
    name = "cluster.routing.classifier",
    havingValue = "semantic",
    matchIfMissing = true)
public class SemanticRouter {

  private static final Logger log = LoggerFactory.getLogger(SemanticRouter.class);

  /** Prefix of the routes that name an MCP tool, e.g. {@code tool:web_search}. */
  public static final String TOOL_PREFIX = "tool:";

  /** Only the last this-many characters of a prompt are embedded. */
  static final int MAX_CHARS = 512;

  /** Distinct prompts whose route scores are kept (resolve and classify score the same text). */
  static final int CACHE_SIZE = 64;

  private static final String PROBE = "probe";
  private static final String FAST = "fast";

  /** Routes the RAG probe arbitrates between. */
  private static final Set<String> KNOWLEDGE = Set.of(FAST, PROBE, "rag");

  /**
   * Routes that act on code or a plan rather than answer a question: only a confident match picks
   * one over the keyword default. "Describe for me the changes in Java version 28" led "review" by
   * 0.014 (score 0.270) and went to the code-review agent, which said Java 28 doesn't exist; the
   * default (StrongAgent, with web search) answers such a question.
   */
  private static final Set<String> ACTIONS = Set.of("review", "code", "plan");

  private record Example(String route, float[] vector) {}

  /**
   * The two best routes for a prompt.
   *
   * @param route the best route
   * @param score its score (mean cosine similarity of its closest examples)
   * @param runnerUp the best other route
   * @param runnerUpScore its score
   */
  public record Match(
      @Nullable String route, double score, @Nullable String runnerUp, double runnerUpScore) {

    /**
     * How far the best route leads the runner-up.
     *
     * @return {@code score - runnerUpScore}
     */
    public double margin() {
      return score - runnerUpScore;
    }

    /**
     * Whether the best route is an MCP tool.
     *
     * @return {@code true} for a {@code tool:} route
     */
    public boolean isTool() {
      return String.valueOf(route).startsWith(TOOL_PREFIX);
    }

    private String describe() {
      return String.format(
          Locale.ROOT,
          "route=%s score=%.3f margin=%.3f runnerUp=%s",
          route,
          score,
          margin(),
          runnerUp);
    }
  }

  /**
   * The tool choice for a prompt.
   *
   * @param tool the MCP tool to run, or {@code null}
   * @param confidentNonTool whether the router is confident the prompt is not a tool request (then
   *     no tool should be matched through the conversation's context either)
   */
  public record ToolChoice(@Nullable String tool, boolean confidentNonTool) {}

  /**
   * A confidence bar: the leader's minimum score and its minimum lead over the runner-up.
   *
   * @param minScore minimum score
   * @param margin minimum margin
   */
  public record Bar(double minScore, double margin) {

    boolean passes(final Match m) {
      return m.score() >= minScore && m.margin() >= margin;
    }
  }

  private final EmbeddingModel model;
  private final List<Example> examples;
  private final double minScore;
  private final double margin;
  private final Bar toolBar;
  private final int topK;
  private final Map<String, Map<String, Double>> cache =
      Collections.synchronizedMap(
          new LinkedHashMap<>(CACHE_SIZE, 0.75f, true) {
            private static final long serialVersionUID = 1L;

            @Override
            protected boolean removeEldestEntry(final Map.Entry<String, Map<String, Double>> e) {
              return size() > CACHE_SIZE;
            }
          });

  /**
   * Creates the router from the route examples resource.
   *
   * @param model the shared embedding model
   * @param resource classpath resource with the route examples ({@code
   *     cluster.routing.semantic.routes})
   * @param minScore the best route's minimum score ({@code cluster.routing.semantic.min-score})
   * @param margin the lead over the runner-up it needs ({@code cluster.routing.semantic.margin})
   * @param toolMinScore a tool route's minimum score ({@code
   *     cluster.routing.semantic.tool-min-score})
   * @param toolMargin a tool route's minimum lead ({@code cluster.routing.semantic.tool-margin})
   * @param topK how many closest examples of a route are averaged ({@code
   *     cluster.routing.semantic.top-k})
   */
  @Autowired
  public SemanticRouter(
      final AllMiniLmL6V2EmbeddingModel model,
      @Value("${cluster.routing.semantic.routes:routing/routes.tsv}") final String resource,
      @Value("${cluster.routing.semantic.min-score:0.20}") final double minScore,
      @Value("${cluster.routing.semantic.margin:0.08}") final double margin,
      @Value("${cluster.routing.semantic.tool-min-score:0.30}") final double toolMinScore,
      @Value("${cluster.routing.semantic.tool-margin:0.15}") final double toolMargin,
      @Value("${cluster.routing.semantic.top-k:5}") final int topK) {
    this(
        model,
        parse(load(resource)),
        new Bar(minScore, margin),
        new Bar(toolMinScore, toolMargin),
        topK);
  }

  /**
   * Creates the router from route examples.
   *
   * @param model the embedding model
   * @param routeExamples {@code [route, example]} pairs
   * @param routeBar the bar any route's leader must pass
   * @param toolBar the higher bar a tool route must pass to run a tool
   * @param topK how many closest examples of a route are averaged
   */
  SemanticRouter(
      final EmbeddingModel model,
      final List<String[]> routeExamples,
      final Bar routeBar,
      final Bar toolBar,
      final int topK) {
    this.model = model;
    this.minScore = routeBar.minScore();
    this.margin = routeBar.margin();
    this.toolBar = toolBar;
    this.topK = Math.max(1, topK);
    final long t = System.currentTimeMillis();
    final List<TextSegment> segments =
        routeExamples.stream().map(e -> TextSegment.from(e[1])).toList();
    final List<Embedding> vectors = model.embedAll(segments).content();
    final List<Example> loaded = new ArrayList<>(routeExamples.size());
    for (int i = 0; i < routeExamples.size(); i++) {
      loaded.add(new Example(routeExamples.get(i)[0], normalized(vectors.get(i).vector())));
    }
    this.examples = List.copyOf(loaded);
    final long routes = examples.stream().map(Example::route).distinct().count();
    if (routes < 2) {
      throw new IllegalArgumentException("SemanticRouter needs examples for at least two routes");
    }
    log.info(
        "SemanticRouter: embedded {} examples for {} routes in {}ms (min={} margin={} tool {}"
            + " top-k={})",
        examples.size(),
        routes,
        System.currentTimeMillis() - t,
        minScore,
        margin,
        toolBar,
        this.topK);
  }

  /**
   * Parses route examples: one {@code route TAB example} per line; blank lines and lines starting
   * with {@code #} are skipped, and {@code \n} in an example is an escaped newline.
   *
   * @param text the file's text
   * @return {@code [route, example]} pairs
   * @throws IllegalArgumentException for a line without a route and an example
   */
  static List<String[]> parse(final String text) {
    final List<String[]> pairs = new ArrayList<>();
    for (final String line : text.split("\\R")) {
      if (line.isBlank() || line.startsWith("#")) continue;
      final int tab = line.indexOf('\t');
      if (tab <= 0 || line.substring(tab + 1).isBlank()) {
        throw new IllegalArgumentException("Malformed route example line: " + line);
      }
      pairs.add(
          new String[] {
            line.substring(0, tab).strip(), line.substring(tab + 1).replace("\\n", "\n")
          });
    }
    return pairs;
  }

  /**
   * Reads a classpath resource as UTF-8.
   *
   * @param resource the resource path
   * @return its text
   * @throws IllegalStateException when the resource is missing or unreadable
   */
  static String load(final String resource) {
    try (InputStream in = new ClassPathResource(resource).getInputStream()) {
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new IllegalStateException("Route examples not readable: " + resource, e);
    }
  }

  /**
   * Decides a prompt's (non-tool) route, falling back to the keyword decision when unsure, and logs
   * the decision in one line.
   *
   * @param text the routing text (the prompt, or a follow-up joined to its previous question)
   * @param keyword the keyword classifier's decision on the same text
   * @return the decision; {@link PromptClassifier.Decision#fallback()} is the keyword decision's
   *     when the router fell back to it, else {@code false}
   */
  public PromptClassifier.Decision decide(
      final String text, final PromptClassifier.Decision keyword) {
    if (text == null || text.isBlank()) return keyword;
    final Match m = match(text, false);
    final PromptClassifier.Decision decision;
    if (confident(m)) {
      decision =
          new PromptClassifier.Decision(
              Objects.requireNonNull(m.route(), "a confident match has a route"),
              "semantic " + m.describe());
    } else if (m.score() >= minScore
        && KNOWLEDGE.contains(m.route())
        && KNOWLEDGE.contains(m.runnerUp())) {
      decision =
          new PromptClassifier.Decision(
              PROBE, "semantic knowledge tie " + m.describe() + " → probe");
    } else if (keyword.fallback() && m.score() >= minScore && !ACTIONS.contains(m.route())) {
      decision =
          new PromptClassifier.Decision(
              Objects.requireNonNull(m.route(), "a scored match has a route"),
              "semantic leader over keyword default " + m.describe());
    } else {
      decision =
          new PromptClassifier.Decision(
              keyword.category(),
              "semantic fallback (" + m.describe() + ") → keyword: " + keyword.reason(),
              keyword.fallback());
    }
    log.info("SemanticRouter: {} → {}", decision.reason(), decision.category());
    return decision;
  }

  /**
   * Chooses the MCP tool for a prompt from the tool routes and the keyword match, and logs the
   * choice in one line.
   *
   * @param prompt the user prompt
   * @param keywordTool the tool the keyword predicates matched, or {@code null}
   * @return the tool to run (or none) and whether the prompt is confidently not a tool request
   */
  public ToolChoice tool(final String prompt, final @Nullable String keywordTool) {
    if (prompt == null || prompt.isBlank()) return new ToolChoice(keywordTool, false);
    final Match m = match(prompt, true);
    final ToolChoice choice;
    final String why;
    if (m.isTool() && toolBar.passes(m)) {
      choice =
          new ToolChoice(
              Objects.requireNonNull(m.route(), "a tool route").substring(TOOL_PREFIX.length()),
              false);
      why = "tool route";
    } else if (leadsKeywordTool(prompt, m, keywordTool)) {
      choice =
          new ToolChoice(
              Objects.requireNonNull(m.route(), "a tool route").substring(TOOL_PREFIX.length()),
              false);
      why = "tool route over the keyword's tool";
    } else if (m.isTool() || !confident(m)) {
      choice = new ToolChoice(keywordTool, false);
      why = m.isTool() ? "tool route below the tool bar, keyword kept" : "unsure, keyword kept";
    } else {
      choice = new ToolChoice(null, true);
      why = keywordTool == null ? "not a tool" : "not a tool, keyword dropped";
    }
    if (m.isTool() || keywordTool != null) {
      log.info(
          "SemanticRouter: tool {} keyword={} → {} ({})",
          m.describe(),
          keywordTool,
          choice.tool(),
          why);
    }
    return choice;
  }

  // A tool route held under the tool bar by small talk in the same prompt (runner-up fast), while
  // the keywords name another tool: some tool runs either way, so what counts is the leader's
  // margin over the keyword's tool, not over the small talk. "Tell me a joke and then tell me
  // whether I
  // should wear a coat today" led with the weather tool, 0.03 over fast (the joke), and was web
  // searched for its "today" (Ai-router#52). A keyword tool with no route of its own is kept.
  private boolean leadsKeywordTool(
      final String prompt, final Match m, final @Nullable String keywordTool) {
    if (!m.isTool() || keywordTool == null || m.score() < toolBar.minScore()) return false;
    // Only when it is small talk that holds the leader back: a factual runner-up (probe,
    // brainiac) means a question the keyword's tool may well be right for ("what's the current
    // temperature record for Death Valley?" is a web search, not a forecast).
    if (!FAST.equals(m.runnerUp())) return false;
    final Double keywordScore = routeScores(prompt).get(TOOL_PREFIX + keywordTool);
    return keywordScore != null && m.score() - keywordScore >= toolBar.margin();
  }

  private Map<String, Double> routeScores(final String text) {
    // The end of a long text: a follow-up joined to its previous question ends with the prompt.
    final String key = text.length() > MAX_CHARS ? text.substring(text.length() - MAX_CHARS) : text;
    return cache.computeIfAbsent(key, this::scores);
  }

  /**
   * Scores a prompt against every route (embedding it, or reusing the scores of a recent call with
   * the same text) and returns the two best.
   *
   * @param text the prompt
   * @param includeTools whether {@code tool:} routes compete
   * @return the best route and runner-up
   */
  public Match match(final String text, final boolean includeTools) {
    final Map<String, Double> scores = routeScores(text);
    String best = null;
    String second = null;
    double bestScore = Double.NEGATIVE_INFINITY;
    double secondScore = Double.NEGATIVE_INFINITY;
    for (final Map.Entry<String, Double> e : scores.entrySet()) {
      if (!includeTools && e.getKey().startsWith(TOOL_PREFIX)) continue;
      final double s = e.getValue();
      if (s > bestScore) {
        second = best;
        secondScore = bestScore;
        best = e.getKey();
        bestScore = s;
      } else if (s > secondScore) {
        second = e.getKey();
        secondScore = s;
      }
    }
    return new Match(best, bestScore, second, secondScore);
  }

  /**
   * Embeds a text and scores it against every route, bypassing the cache (for benchmarks).
   *
   * @param text the text, already cut to {@link #MAX_CHARS}
   * @return each route's score
   */
  public Map<String, Double> scores(final String text) {
    final float[] q = normalized(model.embed(text).content().vector());
    final Map<String, List<Double>> sims = new HashMap<>();
    for (final Example ex : examples) {
      sims.computeIfAbsent(ex.route(), r -> new ArrayList<>()).add(dot(q, ex.vector()));
    }
    final Map<String, Double> scores = new LinkedHashMap<>();
    sims.forEach(
        (route, values) -> {
          values.sort(Collections.reverseOrder());
          final int k = Math.min(topK, values.size());
          double sum = 0;
          for (int i = 0; i < k; i++) sum += values.get(i);
          scores.put(route, sum / k);
        });
    return scores;
  }

  private boolean confident(final Match m) {
    return m.score() >= minScore && m.margin() >= margin;
  }

  private static float[] normalized(final float... v) {
    double norm = 0;
    for (final float x : v) norm += x * x;
    if (norm == 0) return v;
    final float inv = (float) (1 / Math.sqrt(norm));
    final float[] out = new float[v.length];
    for (int i = 0; i < v.length; i++) out[i] = v[i] * inv;
    return out;
  }

  private static double dot(final float[] a, final float... b) {
    double sum = 0;
    for (int i = 0; i < a.length; i++) sum += a[i] * b[i];
    return sum;
  }
}
