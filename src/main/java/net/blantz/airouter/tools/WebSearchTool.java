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
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.Tool;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import net.blantz.airouter.utils.ToolMode;
import net.blantz.mcp.api.ToolExecutor;
import net.blantz.mcp.api.ToolParameter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * Web search tool backed by a self-hosted SearXNG instance.
 *
 * <p>Issues a JSON-format query against the configured SearXNG endpoint and formats the top results
 * as Markdown for inclusion in a model prompt. Also provides a static heuristic ({@link
 * #isWebSearchRequest(String)}) for detecting prompts that warrant a live web lookup.
 */
@Component
@Order(6)
public class WebSearchTool implements RouterTool {

  private static final Logger log = LoggerFactory.getLogger(WebSearchTool.class);

  private final String searxngUrl;
  private final HttpClient http;
  private final ObjectMapper mapper = new ObjectMapper();

  /**
   * Creates the web search tool with a 10-second connect-timeout HTTP client.
   *
   * @param searxngUrl base URL of the SearXNG instance ({@code searxng.url})
   */
  public WebSearchTool(@Value("${searxng.url}") String searxngUrl) {
    this.searxngUrl = searxngUrl;
    this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
  }

  @Override
  public String name() {
    return "web_search";
  }

  @Override
  public String description() {
    return "Use this tool to search the web for current information, recent news, or any "
        + "topic that may be outside the model's training data or knowledge cutoff. "
        + "Returns the top 5 results from SearXNG (aggregated from Google, Bing, "
        + "DuckDuckGo, Wikipedia, and Stack Overflow). "
        + "Use this when asked to search the web, look something up online, or find "
        + "current news.";
  }

  @Override
  public List<ToolParameter> parameters() {
    return List.of(new ToolParameter("query", "The search query to look up."));
  }

  @Override
  public ToolMode usage() {
    return ToolMode.BOTH;
  }

  @Override
  public Predicate<String> matcher() {
    return WebSearchTool::isWebSearchRequest;
  }

  @Override
  public ToolExecutor executor() {
    return (args, key) -> textContent(search(arg(args, "query")));
  }

  /**
   * Searches the web for the given query and returns the top five results as Markdown.
   *
   * <p>Queries the SearXNG {@code /search} endpoint (general category, JSON format) and renders
   * each result as a title, URL, and content snippet. Returns "No results found." when the search
   * succeeds but is empty, and a graceful "temporarily unavailable" message if the request fails.
   *
   * @param query the search query
   * @return a Markdown-formatted result summary, or a fallback message on error or no results
   */
  @Tool("Search the web for current information, recent events, or to supplement knowledge gaps.")
  public String search(String query) {
    log.info("WebSearchTool: model requested search — query='{}'", query);
    try {
      String url =
          searxngUrl
              + "/search?q="
              + URLEncoder.encode(query, StandardCharsets.UTF_8)
              + "&format=json&categories=general";
      HttpRequest request =
          HttpRequest.newBuilder()
              .uri(URI.create(url))
              .timeout(Duration.ofSeconds(15))
              .GET()
              .build();
      HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
      JsonNode root = mapper.readTree(response.body());
      JsonNode results = root.path("results");
      StringBuilder sb =
          new StringBuilder("### Web Search Results for: ").append(query).append("\n\n");
      int count = 0;
      for (JsonNode result : results) {
        if (count++ >= 5) break;
        sb.append("**").append(result.path("title").asText()).append("**\n");
        sb.append(result.path("url").asText()).append("\n");
        sb.append(result.path("content").asText()).append("\n\n");
      }
      if (count == 0) sb.append("No results found.");
      log.info("WebSearchTool: '{}' -> {} results", query, count);
      return sb.toString();
    } catch (Exception e) {
      log.warn("WebSearchTool: search unavailable -- {}", e.getMessage());
      return "Search is temporarily unavailable. Please try again later.";
    }
  }

  /**
   * Time words that make a question about the present or the news ("who won the game last night",
   * "the latest Kotlin release", "what happened in the markets today"), matched as whole words.
   */
  private static final Pattern RECENCY =
      Pattern.compile(
          "\\b(?:current|currently|latest|newest|recent|recently|breaking|today|today's|tonight"
              + "|yesterday|right now|as of today|last night|this (?:week|weekend|morning|month"
              + "|year))\\b");

  /**
   * Decides whether a prompt should trigger a live web search: only for explicit web/search intent
   * or a question about the present.
   *
   * <p>Matches explicit search intent ("search the web", "look up", "google ..."), the news,
   * questions carrying a recency word (current, latest, recent, today, last night, this week, ...),
   * inherently real-time topics (prices, stock quotes, exchange rates, sports scores) and "who is
   * the new/current/next ..." questions. A plain knowledge question does not match: "Who is Grand
   * Admiral Thrawn?" and "What happened at the Battle of Scarif?" are for the {@code auto}
   * classifier and the RAG probe (before 2026-11-07 every "who is ..." over 20 characters and every
   * "what happened" was web-searched before the knowledge base was asked). Weather and forecast
   * prompts never match (unless they ask to search the web outright): web_search precedes the
   * external {@code get_weather_forecast} tool in the tool list, so matching them here would shadow
   * it. Matching is case-insensitive.
   *
   * @param prompt the user prompt
   * @return {@code true} if the prompt warrants a web search, {@code false} otherwise
   */
  public static boolean isWebSearchRequest(String prompt) {
    String lower = prompt.toLowerCase(Locale.ROOT);

    // Explicit search intent
    if (asksForTheWeb(lower)) return true;

    // Weather/forecast belongs to get_weather_forecast (see above).
    if (lower.contains("weather") || lower.contains("forecast")) return false;

    // The news and the present
    if (lower.contains("in the news")
        || lower.contains("news about")
        || lower.contains("headlines")
        || lower.contains("what's happening")
        || lower.contains("what is happening")
        || RECENCY.matcher(lower).find()) return true;

    // Prices, stocks, sports scores — inherently real-time
    if (lower.contains("price of")
        || lower.contains("stock price")
        || lower.contains("stock market")
        || lower.contains("exchange rate")
        || lower.contains("score of")
        || lower.contains("game score")
        || lower.contains("sports score")) return true;

    // "Who is the new CEO of ...", "what is the status of ..."
    return lower.startsWith("who is the new ")
        || lower.startsWith("who is the next ")
        || lower.startsWith("who are the new ")
        || lower.startsWith("what is the status")
        || lower.startsWith("what is the score");
  }

  /**
   * Whether the prompt asks outright for a web search ("search the web", "look up", "google ...").
   * The router then never answers from the knowledge base instead, even for a news question it
   * holds recent items for (Ai-router#31).
   *
   * @param prompt the user prompt
   * @return {@code true} for explicit search intent
   */
  public static boolean asksForTheWeb(String prompt) {
    String lower = prompt.toLowerCase(Locale.ROOT);
    return lower.contains("search the web")
        || lower.contains("web search")
        || lower.contains("search online")
        || lower.contains("search the internet")
        || lower.contains("look up online")
        || lower.contains("search for")
        || lower.contains("look up")
        || lower.contains("find me ")
        || lower.contains("google ")
        || lower.contains("look it up");
  }
}
