package com.lantz.airouter.mealie;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("RecipeAnthropicService")
class RecipeAnthropicServiceTest {

  private WireMockServer wireMock;
  private RecipeAnthropicService service;

  @BeforeEach
  void setUp() {
    wireMock = new WireMockServer(WireMockConfiguration.options().dynamicPort());
    wireMock.start();

    MealieProperties props = new MealieProperties();
    props.setAnthropicUrl("http://localhost:" + wireMock.port() + "/v1/messages");
    props.setAnthropicApiKey("test-key");
    props.setAnthropicModel("brainiac");
    props.setAnthropicMaxTokens(100);

    service = new RecipeAnthropicService(props, new ObjectMapper());
  }

  @AfterEach
  void tearDown() {
    wireMock.stop();
  }

  @Test
  @DisplayName("generateRecipeJson success returns text content from response")
  void generateRecipeJsonSuccess() throws Exception {
    String body =
        """
        {
          "content": [
            {"type": "text", "text": "{\\"name\\":\\"Pasta\\"}"}
          ]
        }
        """;
    wireMock.stubFor(
        post(urlEqualTo("/v1/messages")).willReturn(aResponse().withStatus(200).withBody(body)));

    String result = service.generateRecipeJson("make pasta");
    assertEquals("{\"name\":\"Pasta\"}", result);
  }

  @Test
  @DisplayName("generateRecipeJson non-200 throws RuntimeException")
  void generateRecipeJsonNon200() {
    wireMock.stubFor(
        post(urlEqualTo("/v1/messages"))
            .willReturn(aResponse().withStatus(401).withBody("unauthorized")));

    assertThrows(RuntimeException.class, () -> service.generateRecipeJson("make pasta"));
  }

  @Test
  @DisplayName("generateRecipeJson empty content array throws RuntimeException")
  void generateRecipeJsonEmptyContent() {
    wireMock.stubFor(
        post(urlEqualTo("/v1/messages"))
            .willReturn(aResponse().withStatus(200).withBody("{\"content\":[]}")));

    assertThrows(RuntimeException.class, () -> service.generateRecipeJson("make pasta"));
  }

  @Test
  @DisplayName("generateRecipeJson null content throws RuntimeException")
  void generateRecipeJsonNullContent() {
    wireMock.stubFor(
        post(urlEqualTo("/v1/messages"))
            .willReturn(aResponse().withStatus(200).withBody("{\"id\":\"msg_123\"}")));

    assertThrows(RuntimeException.class, () -> service.generateRecipeJson("make pasta"));
  }

  @Test
  @DisplayName("generateRecipeJson with no text block throws RuntimeException")
  void generateRecipeJsonNoTextBlock() {
    String body =
        """
        {
          "content": [
            {"type": "tool_use", "id": "tool_1", "name": "fn", "input": {}}
          ]
        }
        """;
    wireMock.stubFor(
        post(urlEqualTo("/v1/messages")).willReturn(aResponse().withStatus(200).withBody(body)));

    assertThrows(RuntimeException.class, () -> service.generateRecipeJson("make pasta"));
  }

  @Test
  @DisplayName("generateRecipeJson strips markdown code fences from model response")
  void generateRecipeJsonStripsMarkdownFences() throws Exception {
    String body =
        """
        {
          "content": [
            {"type": "text", "text": "```json\\n{\\"name\\":\\"Pasta\\"}\\n```"}
          ]
        }
        """;
    wireMock.stubFor(
        post(urlEqualTo("/v1/messages")).willReturn(aResponse().withStatus(200).withBody(body)));

    String result = service.generateRecipeJson("make pasta");
    assertEquals("{\"name\":\"Pasta\"}", result);
  }

  @Test
  @DisplayName("extractJson removes markdown fences")
  void extractJsonFences() {
    String input = "```json\n{\"name\":\"Pasta\"}\n```";
    assertEquals("{\"name\":\"Pasta\"}", RecipeAnthropicService.extractJson(input));
  }

  @Test
  @DisplayName("extractJson leaves plain JSON untouched")
  void extractJsonPlain() {
    String input = "{\"name\":\"Pasta\"}";
    assertEquals("{\"name\":\"Pasta\"}", RecipeAnthropicService.extractJson(input));
  }

  @Test
  @DisplayName("extractJson extracts JSON from surrounding prose")
  void extractJsonFromProse() {
    String input = "For a delicious dish, here is the recipe: {\"name\":\"Pasta\"} Enjoy!";
    assertEquals("{\"name\":\"Pasta\"}", RecipeAnthropicService.extractJson(input));
  }

  @Test
  @DisplayName("extractJson handles malformed fence by falling through to brace extraction")
  void extractJsonMalformedFence() {
    String input = "```json\n{\"name\":\"Pasta\"}";
    assertEquals("{\"name\":\"Pasta\"}", RecipeAnthropicService.extractJson(input));
  }

  @Test
  @DisplayName("extractJson returns trimmed text when no braces found")
  void extractJsonNoBraces() {
    String input = "  no json here  ";
    assertEquals("no json here", RecipeAnthropicService.extractJson(input));
  }

  @Test
  @DisplayName("extractJson falls through to brace extraction when fence has no newline")
  void extractJsonFenceNoNewline() {
    // ``` with no newline — firstNewline == -1, so fence strip is skipped
    String input = "```{\"name\":\"Pasta\"}";
    assertEquals("{\"name\":\"Pasta\"}", RecipeAnthropicService.extractJson(input));
  }
}
