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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class WebSearchToolMutationTest {

  @Test
  void metadata() {
    WebSearchTool tool = new WebSearchTool("http://localhost:1");
    assertThat(tool.name()).isEqualTo("web_search");
    assertThat(tool.description()).contains("search the web");
    assertThat(tool.parameters()).hasSize(1);
    assertThat(tool.parameters().get(0).name()).isEqualTo("query");
    assertThat(tool.usage()).isEqualTo(ToolMode.BOTH);
    assertThat(tool.matcher().test("search the web for cats")).isTrue();
    assertThat(tool.matcher().test("tell me a joke")).isFalse();
  }

  @Test
  void executorWrapsSearchResult() throws Exception {
    WireMockServer wm =
        new WireMockServer(WireMockConfiguration.options().dynamicPort().bindAddress(LOOPBACK));
    wm.start();
    try {
      wm.stubFor(
          get(urlPathEqualTo("/search"))
              .willReturn(aResponse().withStatus(200).withBody("{\"results\":[]}")));
      WebSearchTool tool = new WebSearchTool("http://" + LOOPBACK + ":" + wm.port());
      ArrayNode out =
          tool.executor().execute(JsonNodeFactory.instance.objectNode().put("query", "cats"), "k");
      assertThat(out).hasSize(1);
      assertThat(out.get(0).path("text").asText())
          .isEqualTo("### Web Search Results for: cats\n\nNo results found.");
    } finally {
      wm.stop();
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "search the internet please",
        "google cats",
        "show me the headlines",
        "the price of gold",
        "apple stock price",
        "the game score",
        "the sports score"
      })
  void singleKeywordMatches(final String prompt) {
    assertThat(WebSearchTool.isWebSearchRequest(prompt)).isTrue();
  }

  @ParameterizedTest
  @ValueSource(strings = {"search the internet please", "google cats"})
  void asksForTheWebSingleKeyword(final String prompt) {
    assertThat(WebSearchTool.asksForTheWeb(prompt)).isTrue();
  }

  @Test
  void plainPromptIsNotWebSearch() {
    assertThat(WebSearchTool.isWebSearchRequest("a sports scoring design")).isFalse();
    assertThat(WebSearchTool.isWebSearchRequest("my scores")).isFalse();
  }
}
