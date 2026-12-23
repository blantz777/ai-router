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
import net.blantz.airouter.utils.ToolMode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@DisplayName("WebSearchTool")
class WebSearchToolTest {

  @Test
  @DisplayName("it is web_search, for models and MCP clients, with the query as its one parameter")
  void itIsOfferedAsWebSearchWithOneParameter() {
    WebSearchTool tool = new WebSearchTool("http://localhost:1");
    assertAll(
        () -> assertEquals("web_search", tool.name()),
        () -> assertTrue(tool.description().contains("search the web")),
        () -> assertEquals(1, tool.parameters().size()),
        () -> assertEquals("query", tool.parameters().get(0).name()),
        () -> assertEquals(ToolMode.BOTH, tool.usage()),
        () -> assertTrue(tool.matcher().test("search the web for cats")),
        () -> assertFalse(tool.matcher().test("tell me a joke")));
  }

  @Nested
  @DisplayName("search (SearXNG over WireMock)")
  class Search {

    private WireMockServer wireMock;
    private WebSearchTool tool;

    @BeforeEach
    void setUp() {
      wireMock =
          new WireMockServer(WireMockConfiguration.options().dynamicPort().bindAddress(LOOPBACK));
      wireMock.start();
      tool = new WebSearchTool("http://" + LOOPBACK + ":" + wireMock.port());
    }

    @AfterEach
    void tearDown() {
      wireMock.stop();
    }

    @Test
    @DisplayName("formats top-5 results as Markdown and truncates the rest")
    void formatsTopFiveResults() {
      StringBuilder results = new StringBuilder();
      for (int i = 1; i <= 8; i++) {
        if (i > 1) results.append(',');
        results
            .append("{\"title\":\"Title ")
            .append(i)
            .append("\",\"url\":\"https://example.com/")
            .append(i)
            .append("\",\"content\":\"Snippet ")
            .append(i)
            .append("\"}");
      }
      String body = "{\"results\":[" + results + "]}";
      wireMock.stubFor(
          get(urlPathEqualTo("/search")).willReturn(aResponse().withStatus(200).withBody(body)));

      String out = tool.search("quantum computing");

      assertAll(
          () -> assertTrue(out.startsWith("### Web Search Results for: quantum computing")),
          () -> assertTrue(out.contains("**Title 1**")),
          () -> assertTrue(out.contains("https://example.com/1")),
          () -> assertTrue(out.contains("Snippet 1")),
          () -> assertTrue(out.contains("**Title 5**")),
          // 6th+ results must be truncated (only top-5 rendered)
          () -> assertFalse(out.contains("**Title 6**")),
          () -> assertFalse(out.contains("No results found.")));
    }

    @Test
    @DisplayName("encodes the query and hits the /search endpoint with json+general params")
    void encodesQueryInRequest() {
      wireMock.stubFor(
          get(urlPathEqualTo("/search"))
              .willReturn(aResponse().withStatus(200).withBody("{\"results\":[]}")));

      tool.search("c++ & rust");

      wireMock.verify(
          getRequestedFor(urlPathEqualTo("/search"))
              .withQueryParam("q", equalTo("c++ & rust"))
              .withQueryParam("format", equalTo("json"))
              .withQueryParam("categories", equalTo("general")));
    }

    @Test
    @DisplayName("returns 'No results found.' when results array is empty")
    void emptyResults() {
      wireMock.stubFor(
          get(urlPathEqualTo("/search"))
              .willReturn(aResponse().withStatus(200).withBody("{\"results\":[]}")));

      String out = tool.search("obscure nonexistent query");

      assertAll(
          () -> assertTrue(out.contains("### Web Search Results for: obscure nonexistent query")),
          () -> assertTrue(out.contains("No results found.")));
    }

    @Test
    @DisplayName("called as a tool, it answers with the search result as one text block")
    void calledAsAToolItAnswersWithTheResultAsText() throws Exception {
      wireMock.stubFor(
          get(urlPathEqualTo("/search"))
              .willReturn(aResponse().withStatus(200).withBody("{\"results\":[]}")));

      ArrayNode out =
          tool.executor().execute(JsonNodeFactory.instance.objectNode().put("query", "cats"), "k");

      assertEquals(1, out.size());
      assertEquals(
          "### Web Search Results for: cats\n\nNo results found.",
          out.get(0).path("text").asText());
    }

    @Test
    @DisplayName("returns 'No results found.' when results key is absent")
    void missingResultsKey() {
      wireMock.stubFor(
          get(urlPathEqualTo("/search")).willReturn(aResponse().withStatus(200).withBody("{}")));

      String out = tool.search("anything");

      assertTrue(out.contains("No results found."));
    }

    @Test
    @DisplayName("returns the fallback message on malformed (non-JSON) body")
    void malformedBody() {
      wireMock.stubFor(
          get(urlPathEqualTo("/search"))
              .willReturn(aResponse().withStatus(200).withBody("this is not json <<<")));

      String out = tool.search("anything");

      assertEquals("Search is temporarily unavailable. Please try again later.", out);
    }

    @Test
    @DisplayName("returns the fallback message when the endpoint is unreachable")
    void unreachableEndpoint() {
      // Point at a dead port so the HTTP send throws.
      WebSearchTool dead = new WebSearchTool("http://localhost:1");
      String out = dead.search("anything");
      assertEquals("Search is temporarily unavailable. Please try again later.", out);
    }
  }

  @Nested
  @DisplayName("isWebSearchRequest heuristic")
  class IsWebSearchRequest {

    // ── Explicit search intent ──────────────────────────────────────────────
    @ParameterizedTest(name = "explicit intent: \"{0}\"")
    @ValueSource(
        strings = {
          "Please search the web for cats",
          "do a web search now",
          "search online for tutorials",
          "look up online how to bake bread",
          "search for the nearest cafe",
          "can you look up the capital of Peru",
          "find me a good restaurant",
          "google the latest movies",
          "google cats",
          "search the internet please",
          "I forgot, just look it up"
        })
    void explicitSearchIntent(String prompt) {
      assertTrue(WebSearchTool.isWebSearchRequest(prompt));
      assertTrue(WebSearchTool.asksForTheWeb(prompt));
    }

    // ── Current / recent information ────────────────────────────────────────
    @ParameterizedTest(name = "recency: \"{0}\"")
    @ValueSource(
        strings = {
          "give me the current news",
          "what's the latest news",
          "any recent news today",
          "show me today's news",
          "what is in the news",
          "tell me what's happening",
          "explain what is happening",
          "describe what happened yesterday",
          "what is going on right now",
          "as of today how many states",
          "who is the president currently",
          "the latest iPhone specs",
          "any recent developments",
          "breaking developments",
          "show me the headlines"
        })
    void recencyKeywords(String prompt) {
      assertTrue(WebSearchTool.isWebSearchRequest(prompt));
    }

    // ── Prices, stocks, sports — real-time ──────────────────────────────────
    @ParameterizedTest(name = "realtime: \"{0}\"")
    @ValueSource(
        strings = {
          "the price of gold today",
          "the stock price of Apple",
          "how is the stock market doing",
          "the exchange rate for euros",
          "the score of the Lakers game",
          "the game score last night",
          "tonight's sports score",
          // with no word about the time in them
          "the price of gold",
          "apple stock price",
          "the game score",
          "the sports score"
        })
    void realtimeKeywords(String prompt) {
      assertTrue(WebSearchTool.isWebSearchRequest(prompt));
    }

    // ── Weather prompts must NOT match web_search (they route to the dedicated
    //    get_weather_forecast tool, which web_search would otherwise shadow) ──
    @ParameterizedTest(name = "weather not web_search: \"{0}\"")
    @ValueSource(
        strings = {
          "What is the weather in Las Vegas, NV",
          "the weather for Saturday",
          "the forecast for the weekend"
        })
    void weatherDoesNotMatchWebSearch(String prompt) {
      assertFalse(WebSearchTool.isWebSearchRequest(prompt));
    }

    // ── startsWith entity questions (length > 20) ───────────────────────────
    @ParameterizedTest(name = "entity-question: \"{0}\"")
    @ValueSource(
        strings = {
          "who is the new ceo of acme corp",
          "who are the current board members",
          "what is the current population of france",
          "what is the latest version of java",
          "what is the status of the merger deal",
          "what is the score in the final match",
          "what is the price of bitcoin today now"
        })
    void entityStartsWithQuestions(String prompt) {
      assertTrue(WebSearchTool.isWebSearchRequest(prompt));
    }

    @ParameterizedTest(name = "knowledge question, not web_search: \"{0}\"")
    @ValueSource(
        strings = {
          "who is bob",
          "Who is Grand Admiral Thrawn?",
          "Who are the main characters in Deep Space Nine?",
          "What happened at the Battle of Scarif?",
          "What happened to the dinosaurs?",
          "Who is the author of The Hobbit?",
          "what is the price"
        })
    void knowledgeQuestionsAreNotWebSearches(String prompt) {
      assertFalse(WebSearchTool.isWebSearchRequest(prompt));
    }

    @ParameterizedTest(name = "present-tense question: \"{0}\"")
    @ValueSource(
        strings = {
          "who won the game last night",
          "what did the Fed announce this week",
          "What happened in the markets today?",
          "what are today's top headlines",
          "any news about the Mars mission",
          "who is the next James Bond",
          "who are the new members of the board"
        })
    void presentTenseQuestions(String prompt) {
      assertTrue(WebSearchTool.isWebSearchRequest(prompt));
    }

    @Test
    @DisplayName("recency words match whole words only")
    void recencyWholeWords() {
      assertAll(
          () -> assertFalse(WebSearchTool.isWebSearchRequest("explain eddy currents in a motor")),
          () -> assertFalse(WebSearchTool.isWebSearchRequest("how do I undercurrently sing")));
    }

    @Test
    @DisplayName("weather words exclude web_search unless the prompt asks to search the web")
    void weatherExclusion() {
      assertAll(
          () -> assertFalse(WebSearchTool.isWebSearchRequest("what's the weather today")),
          () -> assertFalse(WebSearchTool.isWebSearchRequest("the latest forecast for Denver")),
          () ->
              assertTrue(
                  WebSearchTool.isWebSearchRequest("search the web for weather radar apps")));
    }

    // ── Negatives: hit none of the keyword arms ─────────────────────────────
    @ParameterizedTest(name = "negative: \"{0}\"")
    @ValueSource(
        strings = {
          "write me a poem about the sea",
          "explain how photosynthesis works",
          "translate hello into spanish",
          "summarize this paragraph for me",
          "what is two plus two",
          "tell me a joke",
          "how do I sort a list in python",
          "a sports scoring design",
          "my scores"
        })
    void negatives(String prompt) {
      assertFalse(WebSearchTool.isWebSearchRequest(prompt));
    }

    @Test
    @DisplayName("matching is case-insensitive")
    void caseInsensitive() {
      assertTrue(WebSearchTool.isWebSearchRequest("SEARCH THE WEB FOR PUPPIES"));
    }
  }
}
