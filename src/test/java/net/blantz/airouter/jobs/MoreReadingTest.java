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

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static net.blantz.airouter.TestNet.LOOPBACK;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import java.util.Optional;
import java.util.Set;
import net.blantz.airouter.config.LogCapture;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("MoreReading")
class MoreReadingTest {

  private static final String RESULT =
      "{\"results\":[{\"url\":\"https://wiki.org/x\",\"title\":\"Wiki\"}]}";
  private static WireMockServer searx;

  @BeforeAll
  static void start() {
    searx = new WireMockServer(WireMockConfiguration.options().dynamicPort().bindAddress(LOOPBACK));
    searx.start();
  }

  @AfterAll
  static void stop() {
    searx.stop();
  }

  @BeforeEach
  void reset() {
    searx.resetAll();
  }

  private MoreReading reading() {
    return new MoreReading("http://" + LOOPBACK + ":" + searx.port());
  }

  private static void answer(final int status, final String body) {
    searx.stubFor(
        get(urlPathEqualTo("/search")).willReturn(aResponse().withStatus(status).withBody(body)));
  }

  @Test
  @DisplayName("the first result on a site the story isn't from")
  void finds() {
    answer(
        200,
        "{\"results\":[{\"url\":\"https://www.macrumors.com/a\",\"title\":\"same site\"},"
            + "{\"url\":\"ftp://x.org/f\",\"title\":\"ftp\"},{\"url\":\"no host\"},"
            + "{\"url\":\"http:opaque\",\"title\":\"http, but no host\"},"
            + "{\"url\":\"https://wiki.org/iPhone\",\"title\":\" iPhone - Wiki \"}]}");
    assertEquals(
        Optional.of(new MoreReading.Link("iPhone - Wiki", "https://wiki.org/iPhone")),
        reading().find("iPhone 18", Set.of("macrumors.com")));
  }

  @Test
  @DisplayName("nothing when unset, failing, empty or unreachable")
  void nothing() {
    assertTrue(new MoreReading("").find("q", Set.of()).isEmpty());
    // An error page's body is not read, even when it looks like results.
    answer(503, RESULT);
    assertTrue(reading().find("q", Set.of()).isEmpty());
    answer(200, "{\"results\":[]}");
    assertTrue(reading().find("q", Set.of()).isEmpty());
    answer(200, "not json");
    assertTrue(reading().find("q", Set.of()).isEmpty());
    assertTrue(new MoreReading("http://" + LOOPBACK + ":1").find("q", Set.of()).isEmpty());
    assertTrue(new MoreReading("bad url ::").find("q", Set.of()).isEmpty());
  }

  @Test
  @DisplayName("a blank query doesn't search")
  void aBlankQueryDoesNotSearch() {
    answer(200, RESULT);
    assertTrue(reading().find(" ", Set.of()).isEmpty());
    searx.verify(0, getRequestedFor(urlPathEqualTo("/search")));
  }

  @Test
  @DisplayName("an interrupt gives no link and is still set for the caller")
  void anInterruptGivesNoLinkAndIsKept() {
    answer(200, RESULT);
    Thread.currentThread().interrupt();
    try {
      assertTrue(reading().find("q", Set.of()).isEmpty());
      assertTrue(Thread.currentThread().isInterrupted());
    } finally {
      Thread.interrupted();
    }
  }

  @Test
  @DisplayName("the same outlet on another country domain is the same site")
  void sameSite() {
    answer(
        200,
        "{\"results\":[{\"url\":\"https://www.bbc.com/news/x\",\"title\":\"BBC\"},"
            + "{\"url\":\"https://theguardian.com/y\",\"title\":\"Guardian\"}]}");
    assertEquals(
        "https://theguardian.com/y", reading().find("q", Set.of("bbc.co.uk")).orElseThrow().url());
    assertEquals("bbc", MoreReading.site("feeds.bbc.co.uk"));
    assertEquals("com", MoreReading.site("com"));
  }

  @Test
  @DisplayName("host: lower case without www, empty when there is none")
  void host() {
    assertEquals("bbc.co.uk", MoreReading.host("https://WWW.BBC.co.uk/news"));
    assertEquals("wiki.org", MoreReading.host("https://wiki.org/x"));
    assertEquals("", MoreReading.host("no-scheme"));
    assertEquals("", MoreReading.host("http://bad host/"));
  }

  @Test
  @DisplayName("with no SearXNG address it doesn't try a search, so nothing is logged as failed")
  void withNoAddressNoSearchIsTried() {
    try (LogCapture log = new LogCapture(MoreReading.class)) {
      assertTrue(new MoreReading(" ").find("q", Set.of()).isEmpty());
      assertEquals(java.util.List.of(), log.lines());
    }
  }
}
