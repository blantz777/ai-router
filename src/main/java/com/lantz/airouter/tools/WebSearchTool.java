package com.lantz.airouter.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class WebSearchTool {

  private static final Logger log = LoggerFactory.getLogger(WebSearchTool.class);

  private final String searxngUrl;
  private final HttpClient http;
  private final ObjectMapper mapper = new ObjectMapper();

  public WebSearchTool(@Value("${searxng.url}") String searxngUrl) {
    this.searxngUrl = searxngUrl;
    this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
  }

  public String search(String query) {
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

  public static boolean isWebSearchRequest(String prompt) {
    String lower = prompt.toLowerCase();
    return lower.contains("search the web")
        || lower.contains("web search")
        || lower.contains("search online")
        || lower.contains("look up online")
        || lower.contains("current news")
        || lower.contains("latest news");
  }
}
