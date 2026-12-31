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

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static net.blantz.airouter.TestNet.LOOPBACK;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import java.nio.charset.StandardCharsets;
import java.util.List;
import net.blantz.airouter.utils.ToolMode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

@DisplayName("FetchPageTool")
class FetchPageToolTest {

  @Test
  @DisplayName("it is fetch_page, for models and MCP clients, with the URL as its one parameter")
  void itIsOfferedAsFetchPageWithOneParameter() {
    FetchPageTool tool = new FetchPageTool(100, 1);
    assertAll(
        () -> assertEquals("fetch_page", tool.name()),
        () -> assertTrue(tool.description().contains("Fetches a web page by URL")),
        () -> assertEquals(1, tool.parameters().size()),
        () -> assertEquals("url", tool.parameters().get(0).name()),
        () -> assertEquals(ToolMode.BOTH, tool.usage()),
        () -> assertTrue(tool.matcher().test("fetch https://example.com")),
        () -> assertFalse(tool.matcher().test("hello")));
  }

  @Test
  @DisplayName("the charset a Content-Type names is used when Java knows it")
  void theCharsetAContentTypeNames() {
    assertAll(
        () -> assertEquals("ISO-8859-1", FetchPageTool.charset("text/html; charset=ISO-8859-1")),
        () -> assertEquals("utf-8", FetchPageTool.charset("text/html; Charset=\"utf-8\"")),
        () -> assertNull(FetchPageTool.charset("text/html")),
        () -> assertNull(FetchPageTool.charset("text/html; charset=no-such-set")));
  }

  @Nested
  @DisplayName("fetch (HTTP over WireMock)")
  class Fetch {

    private WireMockServer wireMock;
    private String baseUrl;

    @BeforeEach
    void setUp() {
      wireMock =
          new WireMockServer(WireMockConfiguration.options().dynamicPort().bindAddress(LOOPBACK));
      wireMock.start();
      baseUrl = "http://" + LOOPBACK + ":" + wireMock.port();
    }

    @AfterEach
    void tearDown() {
      wireMock.stop();
    }

    /** A tool allowed to fetch WireMock, which listens on loopback. */
    private FetchPageTool local(final int maxChars, final int timeout) {
      final FetchPageTool tool = new FetchPageTool(maxChars, timeout);
      tool.setAllowedUrls(List.of(baseUrl));
      return tool;
    }

    private void html(final String path, final int status, final String body) {
      wireMock.stubFor(
          get(urlPathEqualTo(path))
              .willReturn(
                  aResponse()
                      .withStatus(status)
                      .withHeader("Content-Type", "text/html")
                      .withBody(body)));
    }

    private void redirect(final String path, final int status, final String location) {
      wireMock.stubFor(
          get(urlPathEqualTo(path))
              .willReturn(aResponse().withStatus(status).withHeader("Location", location)));
    }

    @Test
    @DisplayName("called as a tool, it answers with the page's text as one text block")
    void calledAsAToolItAnswersWithThePageText() throws Exception {
      html("/p", 200, "<html><body><p>Executor text.</p></body></html>");

      ArrayNode out =
          local(6000, 5)
              .executor()
              .execute(JsonNodeFactory.instance.objectNode().put("url", baseUrl + "/p"), "k");

      assertEquals(1, out.size());
      assertEquals("text", out.get(0).path("type").asText());
      assertEquals("Executor text.", out.get(0).path("text").asText());
    }

    @Test
    @DisplayName("extracts <article> text and strips script/style/nav/footer boilerplate")
    void extractsArticleAndStripsBoilerplate() {
      String html =
          "<html><head><script>var x=1;</script><style>body{color:red}</style></head>"
              + "<body><nav>Home | About</nav><header>Site Header</header><div>Outside text.</div>"
              + "<article><p>This is the real article content.</p><p>Second paragraph.</p></article>"
              + "<footer>Copyright 2026</footer></body></html>";
      wireMock.stubFor(
          get(urlPathEqualTo("/page"))
              .willReturn(
                  aResponse()
                      .withStatus(200)
                      .withHeader("Content-Type", "text/html; charset=utf-8")
                      .withBody(html)));

      FetchPageTool tool = local(6000, 5);
      String result = tool.fetch(baseUrl + "/page");

      assertAll(
          // the article alone: not the rest of the body with it
          () -> assertEquals("This is the real article content. Second paragraph.", result),
          () -> assertFalse(result.contains("Home | About")),
          () -> assertFalse(result.contains("Site Header")),
          () -> assertFalse(result.contains("Copyright 2026")),
          () -> assertFalse(result.contains("color:red")));
    }

    @Test
    @DisplayName("falls back to body text when no <article> or <main> tag is present")
    void fallsBackToBodyText() {
      String html = "<html><body><div>Just a div with some text content here.</div></body></html>";
      wireMock.stubFor(
          get(urlPathEqualTo("/page"))
              .willReturn(
                  aResponse()
                      .withStatus(200)
                      .withHeader("Content-Type", "text/html")
                      .withBody(html)));

      FetchPageTool tool = local(6000, 5);
      String result = tool.fetch(baseUrl + "/page");

      assertTrue(result.contains("Just a div with some text content here."));
    }

    @Test
    @DisplayName("truncates text longer than maxChars and appends a truncation marker")
    void truncatesLongText() {
      String html =
          "<html><body><article><p>0123456789012345678901234567890123456789</p>"
              + "</article></body></html>";
      wireMock.stubFor(
          get(urlPathEqualTo("/page"))
              .willReturn(
                  aResponse()
                      .withStatus(200)
                      .withHeader("Content-Type", "text/html")
                      .withBody(html)));

      FetchPageTool tool = local(20, 5);
      String result = tool.fetch(baseUrl + "/page");

      assertAll(
          () -> assertTrue(result.startsWith("01234567890123456789")),
          () -> assertTrue(result.endsWith("... [truncated]")),
          () -> assertEquals(20 + "... [truncated]".length(), result.length()));
      // A text of exactly maxChars is whole.
      assertEquals(
          "0123456789012345678901234567890123456789", local(40, 5).fetch(baseUrl + "/page"));
      // A caller's own limit takes the place of max-chars, in both directions.
      assertEquals("0123456789012345678901234567890123456789", tool.fetch(baseUrl + "/page", 40));
      assertEquals("01234" + FetchPageTool.TRUNCATED, local(40, 5).fetch(baseUrl + "/page", 5));
    }

    @Test
    @DisplayName("a failure while reading the page, a negative max-chars here, is a message")
    void aFailureWhileReadingThePageIsAMessageNotAnException() {
      html("/page", 200, "<html><body><article><p>some words</p></article></body></html>");

      final String result = local(-1, 5).fetch(baseUrl + "/page");

      assertTrue(result.startsWith("Unable to fetch this page: "), result);
      assertTrue(result.length() > "Unable to fetch this page: ".length(), result);
    }

    @Test
    @DisplayName("a page is read in the charset its Content-Type names")
    void aPageIsReadInTheCharsetItsContentTypeNames() {
      wireMock.stubFor(
          get(urlPathEqualTo("/latin"))
              .willReturn(
                  aResponse()
                      .withHeader("Content-Type", "text/html; charset=ISO-8859-1")
                      .withBody(
                          "<html><body><p>caf\u00e9</p></body></html>"
                              .getBytes(StandardCharsets.ISO_8859_1))));
      assertEquals("caf\u00e9", local(6000, 5).fetch(baseUrl + "/latin"));
    }

    @Test
    @DisplayName("returns a friendly message for non-HTML content types")
    void rejectsNonHtmlContentType() {
      wireMock.stubFor(
          get(urlPathEqualTo("/file.pdf"))
              .willReturn(
                  aResponse()
                      .withStatus(200)
                      .withHeader("Content-Type", "application/pdf")
                      .withBody("%PDF-1.4 binary content")));

      FetchPageTool tool = local(6000, 5);
      String result = tool.fetch(baseUrl + "/file.pdf");

      assertTrue(result.startsWith("This URL does not appear to be a readable HTML page"));

      // No Content-Type at all is not HTML either, however the body looks.
      wireMock.stubFor(
          get(urlPathEqualTo("/raw")).willReturn(aResponse().withStatus(200).withBody("<p>x</p>")));
      assertEquals(
          "This URL does not appear to be a readable HTML page (content-type: ).",
          tool.fetch(baseUrl + "/raw"));
    }

    @Test
    @DisplayName("returns a message when the extracted text is blank")
    void blankTextContent() {
      String html = "<html><body><script>var x=1;</script></body></html>";
      wireMock.stubFor(
          get(urlPathEqualTo("/empty"))
              .willReturn(
                  aResponse()
                      .withStatus(200)
                      .withHeader("Content-Type", "text/html")
                      .withBody(html)));

      FetchPageTool tool = local(6000, 5);
      String result = tool.fetch(baseUrl + "/empty");

      assertEquals("No readable text content found at this URL.", result);
    }

    @Test
    @DisplayName("refuses addresses on this network unless listed")
    void refusesLocal() {
      String result = new FetchPageTool(6000, 2).fetch(baseUrl + "/page");
      assertTrue(result.contains("addresses on this network can't be fetched"), result);
    }

    @Test
    @DisplayName("follows a redirect, checking each hop")
    void followsRedirects() {
      wireMock.stubFor(
          get(urlPathEqualTo("/old"))
              .willReturn(aResponse().withStatus(302).withHeader("Location", "/new")));
      wireMock.stubFor(
          get(urlPathEqualTo("/new"))
              .willReturn(
                  aResponse()
                      .withStatus(200)
                      .withHeader("Content-Type", "text/html")
                      .withBody("<html><body><p>Moved here.</p></body></html>")));
      assertTrue(local(6000, 5).fetch(baseUrl + "/old").contains("Moved here."));
    }

    @ParameterizedTest(name = "HTTP {0} with a Location is followed")
    @ValueSource(ints = {300, 399})
    void anyStatusFrom300To399WithALocationIsARedirect(final int status) {
      redirect("/moved", status, "/dest");
      html("/dest", 200, "<p>Arrived.</p>");
      assertEquals("Arrived.", local(6000, 5).fetch(baseUrl + "/moved"));
    }

    @Test
    @DisplayName("a Location on a page that answered 200 is not followed")
    void aLocationOnAnOkPageIsNotFollowed() {
      wireMock.stubFor(
          get(urlPathEqualTo("/ok"))
              .willReturn(
                  aResponse()
                      .withStatus(200)
                      .withHeader("Location", "/dest")
                      .withHeader("Content-Type", "text/html")
                      .withBody("<p>Stayed.</p>")));
      html("/dest", 200, "<p>Arrived.</p>");
      assertEquals("Stayed.", local(6000, 5).fetch(baseUrl + "/ok"));
    }

    @ParameterizedTest(name = "HTTP {0} with Location \"{1}\" is reported, its page not read")
    @CsvSource({"400, /dest", "400, ''", "399, ''"})
    void anErrorOrARedirectToNowhereIsReported(final int status, final String location) {
      var answer =
          aResponse()
              .withStatus(status)
              .withHeader("Content-Type", "text/html")
              .withBody("<p>The page of the error.</p>");
      if (!location.isEmpty()) answer = answer.withHeader("Location", location);
      wireMock.stubFor(get(urlPathEqualTo("/status")).willReturn(answer));
      html("/dest", 200, "<p>Arrived.</p>");

      String result = local(6000, 5).fetch(baseUrl + "/status");

      assertTrue(result.contains("HTTP " + status), result);
    }

    @Test
    @DisplayName("five redirects in a row are followed, six are not")
    void fiveRedirectsAreFollowedSixAreNot() {
      for (int i = 0; i < 5; i++) redirect("/five" + i, 302, "/five" + (i + 1));
      html("/five5", 200, "<p>Five hops.</p>");
      for (int i = 0; i < 6; i++) redirect("/six" + i, 302, "/six" + (i + 1));
      html("/six6", 200, "<p>End of chain.</p>");
      FetchPageTool tool = local(6000, 5);

      assertEquals("Five hops.", tool.fetch(baseUrl + "/five0"));
      assertTrue(tool.fetch(baseUrl + "/six0").contains("too many redirects"));
    }

    @Test
    @DisplayName("the timeout is in seconds: a page slower than it is given up on")
    void aPageSlowerThanTheTimeoutIsGivenUpOn() {
      wireMock.stubFor(
          get(urlPathEqualTo("/slow"))
              .willReturn(
                  aResponse()
                      .withStatus(200)
                      .withHeader("Content-Type", "text/html")
                      .withBody("<p>late</p>")
                      .withFixedDelay(1500)));
      assertTrue(local(6000, 1).fetch(baseUrl + "/slow").startsWith("Unable to fetch this page:"));
    }

    @Test
    @DisplayName("a redirect to an address on this network is refused")
    void redirectToLocalRefused() {
      wireMock.stubFor(
          get(urlPathEqualTo("/hop"))
              .willReturn(
                  aResponse()
                      .withStatus(301)
                      .withHeader("Location", "http://10.0.0.247:8080/actuator")));
      String result = local(6000, 5).fetch(baseUrl + "/hop");
      assertTrue(result.contains("addresses on this network can't be fetched"), result);
    }

    @Test
    @DisplayName("stops after too many redirects")
    void tooManyRedirects() {
      wireMock.stubFor(
          get(urlPathEqualTo("/loop"))
              .willReturn(aResponse().withStatus(302).withHeader("Location", "/loop")));
      String result = local(6000, 5).fetch(baseUrl + "/loop");
      assertTrue(result.contains("too many redirects"), result);
    }

    @Test
    @DisplayName("an HTTP error status is reported")
    void httpError() {
      wireMock.stubFor(get(urlPathEqualTo("/gone")).willReturn(aResponse().withStatus(404)));
      String result = local(6000, 5).fetch(baseUrl + "/gone");
      assertTrue(result.contains("HTTP 404"), result);
    }

    @Test
    @DisplayName("returns a failure message when the endpoint is unreachable")
    void unreachableEndpoint() {
      FetchPageTool tool = new FetchPageTool(6000, 2);
      String result = tool.fetch("http://localhost:1/page");

      assertTrue(result.startsWith("Unable to fetch this page:"));
    }
  }

  @Nested
  @DisplayName("isFetchPageRequest heuristic")
  class IsFetchPageRequest {

    @ParameterizedTest(name = "matches: \"{0}\"")
    @ValueSource(
        strings = {
          "please fetch https://example.com/article",
          "can you read this https://example.com/page for me",
          "read the page at https://example.com/page",
          "open this https://example.com/link",
          "open the link https://example.com please",
          "summarize this https://example.com/article",
          "summarise this https://example.com/article",
          "what does this page say https://example.com",
          "what does this say https://example.com/x",
          "scrape https://example.com/data"
        })
    void matchesFetchIntent(String prompt) {
      assertTrue(FetchPageTool.isFetchPageRequest(prompt));
    }

    @Test
    @DisplayName("no URL present, even with fetch keywords")
    void noUrlPresent() {
      assertFalse(FetchPageTool.isFetchPageRequest("please fetch me a coffee"));
    }

    @Test
    @DisplayName("URL present but no fetch/read/summarize intent")
    void urlPresentWithoutIntent() {
      assertFalse(FetchPageTool.isFetchPageRequest("here is a link https://example.com for later"));
    }

    @Test
    @DisplayName("matching is case-insensitive")
    void caseInsensitive() {
      assertTrue(FetchPageTool.isFetchPageRequest("FETCH HTTPS://EXAMPLE.COM/ARTICLE"));
    }
  }
}
