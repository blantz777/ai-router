package com.lantz.airouter.tools;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static com.lantz.airouter.TestNet.LOOPBACK;
import static org.junit.jupiter.api.Assertions.*;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@DisplayName("FetchPageTool")
class FetchPageToolTest {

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

    @Test
    @DisplayName("extracts <article> text and strips script/style/nav/footer boilerplate")
    void extractsArticleAndStripsBoilerplate() {
      String html =
          "<html><head><script>var x=1;</script><style>body{color:red}</style></head>"
              + "<body><nav>Home | About</nav><header>Site Header</header>"
              + "<article><p>This is the real article content.</p><p>Second paragraph.</p></article>"
              + "<footer>Copyright 2026</footer></body></html>";
      wireMock.stubFor(
          get(urlPathEqualTo("/page"))
              .willReturn(
                  aResponse()
                      .withStatus(200)
                      .withHeader("Content-Type", "text/html; charset=utf-8")
                      .withBody(html)));

      FetchPageTool tool = new FetchPageTool(6000, 5);
      String result = tool.fetch(baseUrl + "/page");

      assertAll(
          () -> assertTrue(result.contains("This is the real article content.")),
          () -> assertTrue(result.contains("Second paragraph.")),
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

      FetchPageTool tool = new FetchPageTool(6000, 5);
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

      FetchPageTool tool = new FetchPageTool(20, 5);
      String result = tool.fetch(baseUrl + "/page");

      assertAll(
          () -> assertTrue(result.startsWith("01234567890123456789")),
          () -> assertTrue(result.endsWith("... [truncated]")),
          () -> assertEquals(20 + "... [truncated]".length(), result.length()));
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

      FetchPageTool tool = new FetchPageTool(6000, 5);
      String result = tool.fetch(baseUrl + "/file.pdf");

      assertTrue(result.startsWith("This URL does not appear to be a readable HTML page"));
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

      FetchPageTool tool = new FetchPageTool(6000, 5);
      String result = tool.fetch(baseUrl + "/empty");

      assertEquals("No readable text content found at this URL.", result);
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
