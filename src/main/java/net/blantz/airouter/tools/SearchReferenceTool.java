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
package net.blantz.airouter.tools;

import static net.blantz.airouter.tools.ClusterMcpTools.textContent;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Predicate;
import net.blantz.airouter.reference.ReferenceSearchProperties;
import net.blantz.airouter.reference.ReferenceSearchService;
import net.blantz.mcp.api.ToolExecutor;
import net.blantz.mcp.api.ToolParameter;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * {@code search_reference}: search the mirrored language references and release notes (the declared
 * collection {@code reference}, ingest-watcher#12). Read-only. It is asked for by name: its matcher
 * never matches, so the keyword dispatcher never picks it and chat does not retrieve from the
 * collection by itself.
 *
 * <p>What it returns is text mirrored from public web pages and repositories, so it comes back
 * between the untrusted-data markers (Ai-router#9, #43): a model reads it, it does not take orders
 * from it.
 */
@Component
@Order(8)
public class SearchReferenceTool implements RouterTool {

  private final ReferenceSearchService search;
  private final ReferenceSearchProperties properties;

  /**
   * Creates the tool.
   *
   * @param search the reference search
   * @param properties supplies the default limit
   */
  public SearchReferenceTool(
      final ReferenceSearchService search, final ReferenceSearchProperties properties) {
    this.search = search;
    this.properties = properties;
  }

  @Override
  public String name() {
    return "search_reference";
  }

  @Override
  public String description() {
    return "Search the mirrored programming-language references and release notes: OpenJDK JEPs"
        + " and JDK release feature lists, Python's What's New and the PEPs, MDN's JavaScript"
        + " reference, the finished ECMAScript proposals by edition, react.dev and React's"
        + " changelog, Node.js changelogs. Ask in plain words, e.g. 'which JEP made records"
        + " final' or 'what did Python 3.12 change about f-strings'. Returns passages with their"
        + " source, the document's path and a score. Read-only.";
  }

  @Override
  public List<ToolParameter> parameters() {
    return List.of(
        new ToolParameter("query", "What to look for, in plain words."),
        new ToolParameter(
            "sources",
            "Only search these sources, comma-separated (e.g. openjdk-jeps or"
                + " python-peps,python-whatsnew). Default: all.",
            true),
        new ToolParameter(
            "limit",
            "Number of passages (default "
                + properties.getMaxResults()
                + ", at most "
                + ReferenceSearchService.MAX_LIMIT
                + ").",
            true,
            ToolParameter.Type.INTEGER));
  }

  @Override
  public Predicate<String> matcher() {
    return prompt -> false;
  }

  @Override
  public ToolExecutor executor() {
    return (args, key) -> textContent(run(args));
  }

  private String run(final JsonNode args) {
    final String query = args.path("query").asText("");
    final List<String> sources = new ArrayList<>();
    final JsonNode given = args.path("sources");
    if (given.isArray()) {
      given.forEach(one -> sources.add(one.asText("")));
    } else {
      sources.addAll(List.of(given.asText("").split(",")));
    }
    return render(
        query, search.search(query, sources, args.path("limit").asInt(properties.getMaxResults())));
  }

  /**
   * A result as the tool's text.
   *
   * @param query the question asked
   * @param result what the search gave
   * @return a plain "not available" line with the reason, or the passages between the
   *     untrusted-data markers
   */
  static String render(final String query, final ReferenceSearchService.Result result) {
    if (!result.available()) {
      return "Reference search is not available: " + result.reason() + ".";
    }
    if (result.passages().isEmpty()) {
      return "Reference search found nothing for \"" + query + "\": " + result.reason() + ".";
    }
    final StringBuilder text = new StringBuilder();
    int n = 0;
    for (final ReferenceSearchService.Passage p : result.passages()) {
      n++;
      text.append('[')
          .append(n)
          .append("] source: ")
          .append(p.source())
          .append(" | ")
          .append(p.link().isEmpty() ? "path: " + p.path() : "url: " + p.link())
          .append(" | score: ")
          .append(String.format(Locale.ROOT, "%.3f", p.score()))
          .append('\n')
          .append(p.text().strip())
          .append("\n\n");
    }
    return result.passages().size()
        + " passage(s) from the collection '"
        + result.collection()
        + "' for \""
        + query
        + "\" ("
        + (result.reranked()
            ? "ordered by the reranker"
            : "in vector order: the reranker is off or out of reach")
        + ").\n"
        + LlmToolAdapter.mirrored(text.toString().strip());
  }
}
