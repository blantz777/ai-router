package com.lantz.airouter.tools;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.lantz.airouter.TestNet.LOOPBACK;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.lantz.airouter.utils.ToolMode;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class FetchPageToolMutationTest {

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
  void metadata() {
    FetchPageTool tool = new FetchPageTool(100, 1);
    assertThat(tool.name()).isEqualTo("fetch_page");
    assertThat(tool.description()).contains("Fetches a web page by URL");
    assertThat(tool.parameters()).hasSize(1);
    assertThat(tool.parameters().get(0).name()).isEqualTo("url");
    assertThat(tool.usage()).isEqualTo(ToolMode.BOTH);
    assertThat(tool.matcher().test("fetch https://example.com")).isTrue();
    assertThat(tool.matcher().test("hello")).isFalse();
  }

  @Test
  void executorWrapsFetchedText() throws Exception {
    html("/p", 200, "<html><body><p>Executor text.</p></body></html>");
    ArrayNode out =
        local(6000, 5)
            .executor()
            .execute(JsonNodeFactory.instance.objectNode().put("url", baseUrl + "/p"), "k");
    assertThat(out).hasSize(1);
    assertThat(out.get(0).path("type").asText()).isEqualTo("text");
    assertThat(out.get(0).path("text").asText()).isEqualTo("Executor text.");
  }

  @Test
  void missingContentTypeIsNotHtml() {
    wireMock.stubFor(
        get(urlPathEqualTo("/raw")).willReturn(aResponse().withStatus(200).withBody("<p>x</p>")));
    assertThat(local(6000, 5).fetch(baseUrl + "/raw"))
        .isEqualTo("This URL does not appear to be a readable HTML page (content-type: ).");
  }

  @Test
  void prefersArticleOverRestOfBody() {
    html(
        "/a",
        200,
        "<html><body><div>Outside text.</div><article><p>Inside article.</p></article>"
            + "</body></html>");
    assertThat(local(6000, 5).fetch(baseUrl + "/a")).isEqualTo("Inside article.");
  }

  @Test
  void textOfExactlyMaxCharsIsNotTruncated() {
    html("/e", 200, "<html><body><p>0123456789</p></body></html>");
    assertThat(local(10, 5).fetch(baseUrl + "/e")).isEqualTo("0123456789");
  }

  @Test
  void timeoutIsInSeconds() {
    wireMock.stubFor(
        get(urlPathEqualTo("/slow"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", "text/html")
                    .withBody("<p>late</p>")
                    .withFixedDelay(1500)));
    assertThat(local(6000, 1).fetch(baseUrl + "/slow")).startsWith("Unable to fetch this page:");
  }

  @Test
  void status300WithLocationIsFollowed() {
    redirect("/m", 300, "/dest");
    html("/dest", 200, "<p>Arrived.</p>");
    assertThat(local(6000, 5).fetch(baseUrl + "/m")).isEqualTo("Arrived.");
  }

  @Test
  void status399WithLocationIsFollowed() {
    redirect("/n", 399, "/dest");
    html("/dest", 200, "<p>Arrived.</p>");
    assertThat(local(6000, 5).fetch(baseUrl + "/n")).isEqualTo("Arrived.");
  }

  @Test
  void status400WithLocationIsAnError() {
    wireMock.stubFor(
        get(urlPathEqualTo("/bad"))
            .willReturn(
                aResponse()
                    .withStatus(400)
                    .withHeader("Location", "/dest")
                    .withHeader("Content-Type", "text/html")
                    .withBody("<p>bad</p>")));
    html("/dest", 200, "<p>Arrived.</p>");
    assertThat(local(6000, 5).fetch(baseUrl + "/bad")).contains("HTTP 400");
  }

  @Test
  void okStatusWithLocationIsNotFollowed() {
    wireMock.stubFor(
        get(urlPathEqualTo("/ok"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Location", "/dest")
                    .withHeader("Content-Type", "text/html")
                    .withBody("<p>Stayed.</p>")));
    html("/dest", 200, "<p>Arrived.</p>");
    assertThat(local(6000, 5).fetch(baseUrl + "/ok")).isEqualTo("Stayed.");
  }

  @Test
  void redirectStatusWithoutLocationIsAnError() {
    html("/nl", 399, "<p>No location.</p>");
    assertThat(local(6000, 5).fetch(baseUrl + "/nl")).contains("HTTP 399");
  }

  @Test
  void status400IsAnError() {
    html("/four", 400, "<p>bad request page</p>");
    assertThat(local(6000, 5).fetch(baseUrl + "/four")).contains("HTTP 400");
  }

  @Test
  void fiveRedirectsAreFollowedSixAreNot() {
    for (int i = 0; i < 6; i++) {
      redirect("/r" + i, 302, "/r" + (i + 1));
    }
    html("/r6", 200, "<p>End of chain.</p>");
    html("/s5", 200, "<p>Five hops.</p>");
    for (int i = 0; i < 5; i++) {
      redirect("/s" + i, 302, "/s" + (i + 1));
    }
    FetchPageTool tool = local(6000, 5);
    assertThat(tool.fetch(baseUrl + "/s0")).isEqualTo("Five hops.");
    assertThat(tool.fetch(baseUrl + "/r0")).contains("too many redirects");
  }

  @Test
  void aPageIsReadInTheCharsetItsContentTypeNames() {
    assertThat(FetchPageTool.charset("text/html; charset=ISO-8859-1")).isEqualTo("ISO-8859-1");
    assertThat(FetchPageTool.charset("text/html; Charset=\"utf-8\"")).isEqualTo("utf-8");
    assertThat(FetchPageTool.charset("text/html")).isNull();
    assertThat(FetchPageTool.charset("text/html; charset=no-such-set")).isNull();
    wireMock.stubFor(
        get(urlPathEqualTo("/latin"))
            .willReturn(
                aResponse()
                    .withHeader("Content-Type", "text/html; charset=ISO-8859-1")
                    .withBody(
                        "<html><body><p>caf\u00e9</p></body></html>"
                            .getBytes(java.nio.charset.StandardCharsets.ISO_8859_1))));
    assertThat(local(6000, 5).fetch(baseUrl + "/latin")).isEqualTo("caf\u00e9");
  }
}
