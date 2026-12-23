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

import static net.blantz.airouter.tools.ClusterMcpTools.arg;
import static net.blantz.airouter.tools.ClusterMcpTools.textContent;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.function.Predicate;
import net.blantz.airouter.code.CodeSearchProperties;
import net.blantz.airouter.code.CodeSearchService;
import net.blantz.mcp.api.ToolExecutor;
import net.blantz.mcp.api.ToolParameter;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * MCP tool {@code search_code}: semantic search over the user's own repos (the code collection kept
 * by {@link net.blantz.airouter.code.CodeIndexer}). MCP only — agent clients call it themselves; it
 * is never picked by keyword.
 */
@Component
@Order(7)
@ConditionalOnBooleanProperty(name = "cluster.code-search.enabled", matchIfMissing = true)
public class SearchCodeTool implements RouterTool {

  /** Most results a caller may ask for. */
  static final int MAX_LIMIT = 20;

  private final CodeSearchService search;
  private final CodeSearchProperties properties;

  /**
   * Creates the tool.
   *
   * @param search the code search
   * @param properties supplies the default limit and score
   */
  public SearchCodeTool(final CodeSearchService search, final CodeSearchProperties properties) {
    this.search = search;
    this.properties = properties;
  }

  @Override
  public String name() {
    return "search_code";
  }

  @Override
  public String description() {
    return "Semantic search over the user's own source code (the repos in ~/git/ai: the AI "
        + "router, its libraries, git-agent, ingest-watcher, spock and the rest). Ask in plain "
        + "words, e.g. 'where is the route chosen for a follow-up question' or 'how are Qdrant "
        + "chunks deleted'. Returns the best-matching methods and sections with file path, line "
        + "numbers, a summary, the file's layer, the files it uses and is used by, and the code.";
  }

  @Override
  public List<ToolParameter> parameters() {
    return List.of(
        new ToolParameter("query", "What to look for, in plain words or as code."),
        new ToolParameter("repo", "Only search this repo (folder name, e.g. Ai-router).", true),
        new ToolParameter(
            "include_tests",
            "Also return test code (default false).",
            true,
            ToolParameter.Type.BOOLEAN),
        new ToolParameter(
            "limit",
            "Number of results (default " + properties.getSearch().getMaxResults() + ").",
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
    final String query = arg(args, "query");
    final int limit =
        Math.clamp(args.path("limit").asInt(properties.getSearch().getMaxResults()), 1, MAX_LIMIT);
    try {
      return CodeSearchService.markdown(
          query,
          search.search(
              query,
              args.path("repo").asText(""),
              args.path("include_tests").asBoolean(false),
              limit,
              properties.getSearch().getMinScore()));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return "Code search was interrupted.";
    } catch (Exception e) {
      return "Code search is unavailable: " + e.getMessage();
    }
  }
}
