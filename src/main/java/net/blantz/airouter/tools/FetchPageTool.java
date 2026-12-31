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

import java.io.ByteArrayInputStream;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import net.blantz.airouter.utils.ToolMode;
import net.blantz.airouter.utils.UrlGuard;
import net.blantz.appcommons.GuardedFetcher;
import net.blantz.mcp.api.ToolExecutor;
import net.blantz.mcp.api.ToolParameter;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jspecify.annotations.Nullable;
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

  /** What ends a page's text that was cut at the limit. */
  public static final String TRUNCATED = "... [truncated]";

  private final int maxChars;
  private final GuardedFetcher fetcher;

  private volatile List<String> allowedUrls = List.of();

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
    this.fetcher =
        UrlGuard.fetcher(MAX_PAGE_BYTES, Duration.ofSeconds(timeoutSeconds), () -> allowedUrls)
            .withHops(MAX_REDIRECTS)
            .withAgent("Mozilla/5.0 (compatible; ai-router/1.0)");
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
    return fetch(url, maxChars);
  }

  /**
   * Fetches a page as {@link #fetch(String)} does, with a limit of the caller's (a scheduled job's
   * input may want more of a page than a chat's tool call does).
   *
   * @param url the page to fetch
   * @param most the most characters of extracted text; longer text is cut there and ends in {@link
   *     #TRUNCATED}
   * @return the extracted text, or a fallback message
   */
  public String fetch(final String url, final int most) {
    log.info("FetchPageTool: model requested page — url='{}'", url);
    try {
      final GuardedFetcher.Got got = fetcher.get(url);

      final String contentType = got.type();
      if (!contentType.toLowerCase(Locale.ROOT).contains("html")) {
        log.info("FetchPageTool: '{}' -> non-HTML content-type '{}'", url, contentType);
        return "This URL does not appear to be a readable HTML page (content-type: "
            + contentType
            + ").";
      }

      final Document doc =
          Jsoup.parse(
              new ByteArrayInputStream(got.body()), charset(contentType), got.from().toString());
      doc.select("script, style, nav, header, footer, aside, noscript, iframe, svg, form").remove();
      final Element main = doc.selectFirst("article, main");
      String text = (main != null ? main : doc.body()).text();

      if (text.isBlank()) {
        return "No readable text content found at this URL.";
      }
      if (text.length() > most) {
        text = text.substring(0, most) + TRUNCATED;
      }
      log.info("FetchPageTool: '{}' -> {} chars extracted", url, text.length());
      return text;
    } catch (final GuardedFetcher.Refused e) {
      final String why = UrlGuard.why(e, url);
      log.warn("FetchPageTool: fetch failed for '{}' -- {}", url, why);
      return "Unable to fetch this page: " + why;
    } catch (final java.io.IOException | RuntimeException e) {
      log.warn("FetchPageTool: fetch failed for '{}' -- {}", url, e.getMessage());
      return "Unable to fetch this page: " + e.getMessage();
    }
  }

  private static final Pattern CHARSET =
      Pattern.compile("charset=\\s*\"?([\\w.:-]+)", Pattern.CASE_INSENSITIVE);

  // The charset a Content-Type names when Java knows it; else null, and Jsoup reads the page's own
  // <meta> or takes UTF-8.
  static @Nullable String charset(final String contentType) {
    final java.util.regex.Matcher named = CHARSET.matcher(contentType);
    return named.find() && java.nio.charset.Charset.isSupported(named.group(1))
        ? named.group(1)
        : null;
  }

  /** Redirects followed at most, each one checked like the first URL (Ai-router#10). */
  static final int MAX_REDIRECTS = 5;

  /** The largest page read. */
  static final long MAX_PAGE_BYTES = 8L * 1024 * 1024;

  /**
   * LAN pages fetch_page may read even though they are local ({@code fetch-page.allowed-urls}, URL
   * prefixes, comma-separated); everything else on this network is refused.
   *
   * @param allowedUrls the prefixes
   */
  @org.springframework.beans.factory.annotation.Autowired(required = false)
  public void setAllowedUrls(@Value("${fetch-page.allowed-urls:}") final List<String> allowedUrls) {
    this.allowedUrls = List.copyOf(allowedUrls);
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
