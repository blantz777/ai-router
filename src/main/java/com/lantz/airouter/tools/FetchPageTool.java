package com.lantz.airouter.tools;

import static com.lantz.airouter.utils.ClusterMcpTools.arg;
import static com.lantz.airouter.utils.ClusterMcpTools.textContent;

import com.lantz.airouter.utils.ToolMode;
import com.lantz.mcpserver.ToolExecutor;
import com.lantz.mcpserver.pojo.ToolParameter;
import java.util.List;
import java.util.Locale;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import org.jsoup.Connection;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * Web page reader tool backed by Jsoup.
 *
 * <p>Fetches a URL, strips boilerplate (scripts, nav, footers, ads), and returns the readable
 * article text. Intended as the natural follow-up to {@link WebSearchTool}: search discovers
 * candidate URLs with only a title and short snippet, and this tool reads one of them in full so
 * the model doesn't have to keep refining searches to guess at a page's actual content.
 */
@Component
@Order(7)
public class FetchPageTool implements RouterTool {

  private static final Logger log = LoggerFactory.getLogger(FetchPageTool.class);
  private static final String URL = "url";
  private static final Pattern URL_PATTERN =
      Pattern.compile("https?://\\S+", Pattern.CASE_INSENSITIVE);

  private final int maxChars;
  private final int timeoutMillis;

  /**
   * Creates the page-fetch tool.
   *
   * @param maxChars maximum characters of extracted text to return before truncating ({@code
   *     fetch-page.max-chars}, default 6000)
   * @param timeoutSeconds HTTP connect/read timeout in seconds ({@code fetch-page.timeout-seconds},
   *     default 15)
   */
  public FetchPageTool(
      @Value("${fetch-page.max-chars:6000}") final int maxChars,
      @Value("${fetch-page.timeout-seconds:15}") final int timeoutSeconds) {
    this.maxChars = maxChars;
    this.timeoutMillis = timeoutSeconds * 1000;
  }

  @Override
  public String name() {
    return "fetch_page";
  }

  @Override
  public String description() {
    return "Fetches a web page by URL and returns its main readable text content (article body, "
        + "stripped of navigation, ads, and scripts). Use this AFTER web_search to read the full "
        + "content of a promising result instead of guessing from its title and snippet, or "
        + "whenever the user gives you a specific URL to read or summarize.";
  }

  @Override
  public List<ToolParameter> parameters() {
    return List.of(
        new ToolParameter(
            URL, "The full URL of the page to fetch, e.g. https://example.com/article"));
  }

  @Override
  public ToolMode usage() {
    return ToolMode.BOTH;
  }

  @Override
  public Predicate<String> matcher() {
    return FetchPageTool::isFetchPageRequest;
  }

  @Override
  public ToolExecutor executor() {
    return (args, key) -> textContent(fetch(arg(args, URL)));
  }

  /**
   * Fetches the given URL and extracts its main readable text.
   *
   * <p>Non-HTML responses (PDFs, images, binaries) are detected via {@code Content-Type} and
   * rejected with a friendly message rather than being parsed as HTML.
   *
   * @param url the page to fetch
   * @return the extracted text, truncated to {@code maxChars}; a fallback message on error or for
   *     non-HTML content
   */
  public String fetch(final String url) {
    log.info("FetchPageTool: model requested page — url='{}'", url);
    try {
      final Connection.Response response =
          Jsoup.connect(url)
              .userAgent("Mozilla/5.0 (compatible; ai-router/1.0)")
              .timeout(timeoutMillis)
              .followRedirects(true)
              .ignoreContentType(true)
              .execute();

      final String contentType = response.contentType();
      if (contentType == null || !contentType.toLowerCase(Locale.ROOT).contains("html")) {
        log.info("FetchPageTool: '{}' -> non-HTML content-type '{}'", url, contentType);
        return "This URL does not appear to be a readable HTML page (content-type: "
            + contentType
            + ").";
      }

      final Document doc = response.parse();
      doc.select("script, style, nav, header, footer, aside, noscript, iframe, svg, form").remove();
      final Element main = doc.selectFirst("article, main");
      String text = (main != null ? main : doc.body()).text();

      if (text.isBlank()) {
        return "No readable text content found at this URL.";
      }
      if (text.length() > maxChars) {
        text = text.substring(0, maxChars) + "... [truncated]";
      }
      log.info("FetchPageTool: '{}' -> {} chars extracted", url, text.length());
      return text;
    } catch (final Exception e) {
      log.warn("FetchPageTool: fetch failed for '{}' -- {}", url, e.getMessage());
      return "Unable to fetch this page: " + e.getMessage();
    }
  }

  /**
   * Heuristically decides whether a prompt is asking to fetch, read, or summarize a specific URL.
   *
   * @param prompt the user prompt
   * @return {@code true} if the prompt contains a URL alongside fetch/read/summarize intent
   */
  public static boolean isFetchPageRequest(final String prompt) {
    if (!URL_PATTERN.matcher(prompt).find()) return false;
    final String lower = prompt.toLowerCase(Locale.ROOT);
    return lower.contains("fetch")
        || lower.contains("read this")
        || lower.contains("read the page")
        || lower.contains("open this")
        || lower.contains("open the link")
        || lower.contains("summarize this")
        || lower.contains("summarise this")
        || lower.contains("what does this page say")
        || lower.contains("what does this say")
        || lower.contains("scrape");
  }
}
