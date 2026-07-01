package com.lantz.airouter.tools;

import static com.lantz.airouter.utils.ClusterMcpTools.arg;
import static com.lantz.airouter.utils.ClusterMcpTools.textContent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lantz.airouter.utils.ToolMode;
import com.lantz.mcpserver.ToolExecutor;
import com.lantz.mcpserver.pojo.ToolParameter;
import dev.langchain4j.agent.tool.Tool;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.function.Predicate;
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
   * Heuristically decides whether a prompt should trigger a live web search.
   *
   * <p>Returns true for prompts with explicit search intent (e.g. "search the web", "look up"),
   * requests for current or recent information (news, "latest", "right now"), inherently real-time
   * topics (prices, stock quotes, sports scores), and sufficiently long "who/what is the
   * current/latest…" questions about real-world entities a static model is unlikely to answer
   * accurately. All matching is case-insensitive. Weather/forecast prompts are deliberately
   * excluded so they route to the dedicated {@code get_weather_forecast} tool instead.
   *
   * @param prompt the user prompt
   * @return {@code true} if the prompt warrants a web search, {@code false} otherwise
   */
  public static boolean isWebSearchRequest(String prompt) {
    String lower = prompt.toLowerCase();

    // Explicit search intent
    if (lower.contains("search the web")
        || lower.contains("web search")
        || lower.contains("search online")
        || lower.contains("look up online")
        || lower.contains("search for")
        || lower.contains("look up")
        || lower.contains("find me ")
        || lower.contains("google ")
        || lower.contains("look it up")) return true;

    // Requests for current / recent information
    if (lower.contains("current news")
        || lower.contains("latest news")
        || lower.contains("recent news")
        || lower.contains("today's news")
        || lower.contains("in the news")
        || lower.contains("what's happening")
        || lower.contains("what is happening")
        || lower.contains("what happened")
        || lower.contains("right now")
        || lower.contains("as of today")
        || lower.contains("currently")
        || lower.contains("latest ")
        || lower.contains("recent ")
        || lower.contains("breaking")) return true;

    // Prices, stocks, sports scores — inherently real-time
    if (lower.contains("price of")
        || lower.contains("stock price")
        || lower.contains("stock market")
        || lower.contains("exchange rate")
        || lower.contains("score of")
        || lower.contains("game score")
        || lower.contains("sports score")) return true;

    // Weather/forecast prompts are intentionally NOT matched here: web_search precedes the external
    // get_weather_forecast tool in the tool list, so matching "weather"/"forecast" here would
    // shadow
    // the dedicated weather tool. Letting them fall through routes them to get_weather_forecast.

    // "Who is", "what is", "where is" questions about real-world entities
    // that a static model is unlikely to answer accurately
    return (lower.startsWith("who is ")
            || lower.startsWith("who are ")
            || lower.startsWith("what is the current")
            || lower.startsWith("what is the latest")
            || lower.startsWith("what is the status")
            || lower.startsWith("what is the score")
            || lower.startsWith("what is the price"))
        && lower.length() > 20;
  }
}
