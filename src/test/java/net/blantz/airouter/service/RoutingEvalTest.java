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

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.model.embedding.onnx.allminilml6v2.AllMiniLmL6V2EmbeddingModel;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import net.blantz.airouter.agents.FastAgent;
import net.blantz.airouter.classifier.PromptClassifier;
import net.blantz.airouter.classifier.SemanticRouter;
import net.blantz.airouter.rag.RagProbe;
import net.blantz.airouter.tools.FetchPageTool;
import net.blantz.airouter.tools.GenerateImageTool;
import net.blantz.airouter.tools.WebSearchTool;
import net.blantz.mcp.api.ToolDefinition;
import net.blantz.mcpserver.config.McpToolProvider;
import net.blantz.rag.RagModels;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

/**
 * The labelled routing eval: every row of {@code routing/eval.tsv} goes through the real {@link
 * RouteResolver} logic ({@code resolve} with the {@code auto} hint, then {@code classified}) once
 * with the keyword {@link PromptClassifier} and once with the {@link SemanticRouter}, and the
 * per-route results are printed.
 *
 * <p>What is real and what is stood in:
 *
 * <ul>
 *   <li>Real: {@link PromptClassifier}, {@link SemanticRouter} with the shipped {@code
 *       routing/routes.tsv} and the AllMiniLmL6V2 model, {@link RouteResolver}, {@link
 *       KeywordToolDispatcher} detection, and the production tool predicates in the production
 *       order ({@code generate_image}, {@code web_search}, {@code fetch_page}, then the external
 *       {@code get_weather_forecast}, whose mcpclient predicate matches "weather" or "forecast").
 *   <li>Stood in: the {@link RagProbe}. A real probe needs Qdrant, so a deterministic stand-in
 *       reports a knowledge-base hit for exactly the rows labelled {@code rag} and a miss for every
 *       other row, for the plain probe and for the dated one a news question gets. A {@code probe}
 *       decision is therefore scored as if the probe were perfect; what the eval measures is
 *       whether the classifier sends a prompt to the probe (or to {@code rag} / {@code fast}
 *       directly) rather than to a specialist or the wrong tool.
 * </ul>
 *
 * <p>Two row sets are reported separately: the original {@code routing/eval.tsv} and {@code
 * routing/eval-holdout.tsv}, written later without looking at the router's output (including
 * tool-trap negatives). Besides accuracy the report counts false or wrong tool runs: rows that
 * reached a tool they did not ask for, the worst mistake since the tool executes.
 *
 * <p>An eval row is a tool row when its label is {@code tool:<name>}; the route a prompt takes is
 * {@code tool:<name>} when resolution picked a direct tool (the tool step runs before any agent),
 * else the classified category.
 */
class RoutingEvalTest {

  /**
   * The semantic router must reach this accuracy as well as beat the keyword classifier. The
   * keyword rules score 0.66 here; 0.80 demands a clear improvement while leaving room for the
   * inherently fuzzy rows (fast versus brainiac for a "why" question, plan versus brainiac).
   */
  static final double SEMANTIC_FLOOR = 0.80;

  private static List<String[]> original;
  private static List<String[]> holdout;
  private static List<String[]> rows;
  private static AllMiniLmL6V2EmbeddingModel model;
  private static SemanticRouter semanticRouter;
  private static RouteResolver keyword;
  private static RouteResolver semantic;

  @BeforeAll
  static void setUp() throws IOException {
    original = loadEval("routing/eval.tsv");
    holdout = loadEval("routing/eval-holdout.tsv");
    rows = new ArrayList<>(original);
    rows.addAll(holdout);
    final Set<String> ragPrompts =
        rows.stream().filter(r -> "rag".equals(r[0])).map(r -> r[1]).collect(Collectors.toSet());
    final RagProbe probe = mock(RagProbe.class);
    when(probe.hasRelevantDocuments(anyString()))
        .thenAnswer(inv -> ragPrompts.contains(inv.<String>getArgument(0)));
    // The same stand-in for the dated probe a news question gets (Ai-router#31).
    when(probe.hasRecentDocuments(anyString(), Mockito.any()))
        .thenAnswer(inv -> ragPrompts.contains(inv.<String>getArgument(0)));

    final McpToolProvider mcpTools = mock(McpToolProvider.class, Mockito.CALLS_REAL_METHODS);
    Mockito.doReturn(productionTools()).when(mcpTools).toolDefinitions();
    final ConversationMemoryService memory = new ConversationMemoryService(null);
    final KeywordToolDispatcher tools =
        new KeywordToolDispatcher(
            mcpTools,
            mock(ToolCallSupport.class),
            new ObjectMapper(),
            mock(FastAgent.class),
            memory,
            null);
    final PromptClassifier classifier = new PromptClassifier();
    model = RagModels.embeddingModel();
    // The shipped defaults (application.properties).
    semanticRouter = new SemanticRouter(model, "routing/routes.tsv", 0.20, 0.08, 0.30, 0.15, 5);
    keyword = new RouteResolver(classifier, probe, memory, tools);
    semantic = new RouteResolver(classifier, probe, memory, tools, semanticRouter);
  }

  /** Accuracy and false tool runs of both classifiers over one row set. */
  private record Result(
      double keyword, double semantic, int keywordFalseTools, int semanticFalseTools) {}

  @Test
  void semanticRouterBeatsKeywordRulesOnTheEvalSet() {
    final StringBuilder report = new StringBuilder();
    final Result old = evaluate("original eval.tsv", original, report);
    final Result fresh = evaluate("holdout eval-holdout.tsv", holdout, report);
    final Result all = evaluate("all rows", rows, report);
    System.out.println(report);

    assertThat(old.semantic()).isGreaterThanOrEqualTo(old.keyword());
    assertThat(old.semantic()).isGreaterThanOrEqualTo(SEMANTIC_FLOOR);
    assertThat(fresh.semantic()).isGreaterThanOrEqualTo(fresh.keyword());
    assertThat(all.semanticFalseTools()).isLessThanOrEqualTo(all.keywordFalseTools());
  }

  private static Result evaluate(
      final String name, final List<String[]> set, final StringBuilder report) {
    final Map<String, int[]> perRoute = new TreeMap<>(); // expected → {n, keyword ok, semantic ok}
    final List<String> misses = new ArrayList<>();
    final int[] ok = new int[2];
    final int[] falseTools = new int[2];
    for (final String[] row : set) {
      final String expected = row[0];
      final String[] got = {route(keyword, row[1]), route(semantic, row[1])};
      final int[] counts = perRoute.computeIfAbsent(expected, k -> new int[3]);
      counts[0]++;
      for (int c = 0; c < 2; c++) {
        if (expected.equals(got[c])) {
          counts[c + 1]++;
          ok[c]++;
        } else if (got[c].startsWith(SemanticRouter.TOOL_PREFIX)) {
          falseTools[c]++; // ran a tool the row did not want (or the wrong tool)
        }
      }
      if (!expected.equals(got[0]) || !expected.equals(got[1])) {
        misses.add(
            String.format(
                Locale.ROOT,
                "  %-26s keyword=%-26s semantic=%-26s %s",
                expected,
                got[0],
                got[1],
                abbreviate(row[1])));
      }
    }
    final Result result =
        new Result(
            (double) ok[0] / set.size(), (double) ok[1] / set.size(), falseTools[0], falseTools[1]);
    report.append(String.format(Locale.ROOT, "%nRouting eval, %s (%d rows;", name, set.size()));
    report.append(" RagProbe stand-in: rag rows hit, others miss)\n");
    report.append(
        String.format(Locale.ROOT, "  %-26s %4s %9s %9s%n", "route", "n", "keyword", "semantic"));
    perRoute.forEach(
        (route, c) ->
            report.append(
                String.format(
                    Locale.ROOT,
                    "  %-26s %4d %4d/%-4d %4d/%-4d%n",
                    route,
                    c[0],
                    c[1],
                    c[0],
                    c[2],
                    c[0])));
    report.append(
        String.format(
            Locale.ROOT,
            "  %-26s %4d %9.3f %9.3f%n  %-26s %4s %9d %9d%n",
            "accuracy",
            set.size(),
            result.keyword(),
            result.semantic(),
            "false/wrong tool runs",
            "",
            result.keywordFalseTools(),
            result.semanticFalseTools()));
    report.append("Misrouted by either:\n").append(String.join("\n", misses)).append('\n');
    return result;
  }

  /**
   * Ai-router#52: a weather question beside small talk led with the weather tool by too little over
   * {@code fast} and was web searched for its "today". These prompts are not in the eval sets.
   */
  @Test
  void aWeatherQuestionBesideSmallTalkReachesTheWeatherTool() {
    final String weather = "tool:get_weather_forecast";
    final String search = "tool:web_search";
    assertThat(
            route(semantic, "Tell me a joke and then tell me whether I should wear a coat today"))
        .isEqualTo(weather);
    assertThat(route(semantic, "Tell me a joke, then tell me if I need an umbrella tonight"))
        .isEqualTo(weather);
    assertThat(route(semantic, "should I wear a coat today?")).isEqualTo(weather);
    assertThat(route(semantic, "is it cold out?")).isEqualTo(weather);
    // Not weather: shopping, news, a record.
    assertThat(route(semantic, "which coat should I buy?")).doesNotStartWith("tool:");
    assertThat(route(semantic, "what happened in the markets today?")).isEqualTo(search);
    assertThat(route(semantic, "what's on TV tonight?")).isEqualTo(search);
    assertThat(route(semantic, "what's the current temperature record for Death Valley?"))
        .isEqualTo(search);
  }

  @Test
  void classificationLatency() {
    final List<String> prompts = rows.stream().map(r -> r[1]).toList();
    for (int i = 0; i < 20; i++) model.embed(prompts.get(i)); // warm the ONNX session
    final long[] nanos = new long[prompts.size()];
    for (int i = 0; i < prompts.size(); i++) {
      final long t = System.nanoTime();
      semanticRouter.scores(prompts.get(i)); // uncached: embed + score every example
      nanos[i] = System.nanoTime() - t;
    }
    Arrays.sort(nanos);
    final double p50 = nanos[nanos.length / 2] / 1e6;
    final double p95 = nanos[(int) (nanos.length * 0.95)] / 1e6;
    final double max = nanos[nanos.length - 1] / 1e6;
    System.out.printf(
        Locale.ROOT,
        "%nSemanticRouter latency over %d eval prompts (embed one prompt + score all examples):"
            + " p50=%.2fms p95=%.2fms max=%.2fms%n",
        nanos.length,
        p50,
        p95,
        max);
    assertThat(p50).isLessThan(250);
  }

  /** The route the resolver takes for a non-streaming {@code auto} request without a session. */
  private static String route(final RouteResolver resolver, final String prompt) {
    final RouteDecision decision = resolver.resolve(prompt, "auto", null);
    if (decision.directTool() != null) return SemanticRouter.TOOL_PREFIX + decision.directTool();
    return resolver.classified(decision).category();
  }

  /** The keyword-detected tools in {@code ClusterMcpTools} order, with their real predicates. */
  private static List<ToolDefinition> productionTools() {
    return List.of(
        tool("generate_image", GenerateImageTool::isImageRequest),
        tool("web_search", WebSearchTool::isWebSearchRequest),
        tool("fetch_page", FetchPageTool::isFetchPageRequest),
        // mcpclient's predicateFromName("get_weather_forecast"): any of "weather", "forecast".
        tool(
            "get_weather_forecast",
            p -> {
              final String lower = p.toLowerCase(Locale.ROOT);
              return lower.contains("weather") || lower.contains("forecast");
            }));
  }

  private static ToolDefinition tool(final String name, final Predicate<String> matcher) {
    return ToolDefinition.of(name, name, List.of(), matcher, (args, key) -> null);
  }

  static List<String[]> loadEval(final String resource) throws IOException {
    try (InputStream in = RoutingEvalTest.class.getClassLoader().getResourceAsStream(resource)) {
      final String text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
      final List<String[]> parsed = new ArrayList<>();
      for (final String line : text.split("\\R")) {
        if (line.isBlank() || line.startsWith("#")) continue;
        final int tab = line.indexOf('\t');
        parsed.add(
            new String[] {line.substring(0, tab), line.substring(tab + 1).replace("\\n", "\n")});
      }
      return parsed;
    }
  }

  private static String abbreviate(final String prompt) {
    final String flat = prompt.replace('\n', ' ');
    return flat.length() > 70 ? flat.substring(0, 67) + "..." : flat;
  }
}
