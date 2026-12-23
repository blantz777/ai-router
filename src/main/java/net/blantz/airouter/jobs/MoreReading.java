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
package net.blantz.airouter.jobs;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * A link for more reading about a story: the first web result (SearXNG on mini3, the same search as
 * the {@code web_search} tool) from a site the story's own links aren't on. Any failure is no link;
 * the briefing never waits on it for more than the timeout.
 */
@Component
public class MoreReading {

  private static final Logger log = LoggerFactory.getLogger(MoreReading.class);

  /**
   * A link.
   *
   * @param title the page's title
   * @param url its address
   */
  public record Link(String title, String url) {}

  private final String searxngUrl;
  private final ObjectMapper mapper = new ObjectMapper();
  private final HttpClient http =
      HttpClient.newBuilder()
          .connectTimeout(Duration.ofSeconds(5))
          .followRedirects(HttpClient.Redirect.NORMAL)
          .build();

  /**
   * Creates the search.
   *
   * @param searxngUrl SearXNG's base URL ({@code searxng.url})
   */
  public MoreReading(@Value("${searxng.url:}") final String searxngUrl) {
    this.searxngUrl = searxngUrl;
  }

  /**
   * Finds a page about a story on another site.
   *
   * @param query what to search for (the story's title)
   * @param skipHosts hosts already linked (lower case, without {@code www.})
   * @return the link, or empty when the search fails or finds nothing elsewhere
   */
  public Optional<Link> find(final String query, final Set<String> skipHosts) {
    if (searxngUrl.isBlank() || query.isBlank()) return Optional.empty();
    try {
      final HttpRequest request =
          HttpRequest.newBuilder()
              .uri(
                  URI.create(
                      searxngUrl
                          + "/search?q="
                          + URLEncoder.encode(query, StandardCharsets.UTF_8)
                          + "&format=json&categories=general"))
              .timeout(Duration.ofSeconds(15))
              .GET()
              .build();
      final HttpResponse<String> response =
          http.send(request, HttpResponse.BodyHandlers.ofString());
      if (response.statusCode() != 200) return Optional.empty();
      for (final JsonNode r : mapper.readTree(response.body()).path("results")) {
        final String url = r.path("url").asText("");
        final String host = host(url);
        final Set<String> skipSites = new java.util.HashSet<>();
        skipHosts.forEach(h -> skipSites.add(site(h)));
        if (!host.isEmpty() && !skipSites.contains(site(host)) && url.startsWith("http")) {
          return Optional.of(new Link(r.path("title").asText(url).strip(), url));
        }
      }
    } catch (IOException | RuntimeException e) {
      log.info("Briefing: no more-reading link for '{}' -- {}", query, e.toString());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    return Optional.empty();
  }

  /**
   * Suffix labels that aren't the site's name ({@code bbc.co.uk} and {@code bbc.com} are "bbc").
   */
  private static final Set<String> SUFFIXES =
      Set.of("com", "co", "org", "net", "gov", "edu", "ac", "uk", "ca", "au", "io", "us", "eu");

  /**
   * A host's site name: its last label that isn't a common suffix, so the same outlet on another
   * country domain counts as the same site.
   *
   * @param host a host (lower case)
   * @return the name, {@code ""} for none
   */
  static String site(final String host) {
    final String[] labels = host.split("\\.");
    for (int i = labels.length - 1; i >= 0; i--) {
      if (!SUFFIXES.contains(labels[i])) return labels[i];
    }
    return host;
  }

  /**
   * A URL's host, lower case, without {@code www.}.
   *
   * @param url the URL
   * @return the host, {@code ""} when there is none
   */
  static String host(final String url) {
    try {
      final String h = URI.create(url.strip()).getHost();
      if (h == null) return "";
      final String lower = h.toLowerCase(Locale.ROOT);
      return lower.startsWith("www.") ? lower.substring(4) : lower;
    } catch (IllegalArgumentException e) {
      return "";
    }
  }
}
