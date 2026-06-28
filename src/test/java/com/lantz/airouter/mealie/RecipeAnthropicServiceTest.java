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
import org.springframework.test.util.ReflectionTestUtils;

@DisplayName("RecipeAnthropicService")
class RecipeAnthropicServiceTest {

  private WireMockServer wireMock;
  private RecipeAnthropicService service;

  @BeforeEach
  void setUp() {
    wireMock = new WireMockServer(WireMockConfiguration.options().dynamicPort());
    wireMock.start();

    MealieProperties props = new MealieProperties();
    props.setAnthropicApiKey("test-key");
    props.setAnthropicModel("claude-sonnet-4-6");
    props.setAnthropicMaxTokens(100);

    service = new RecipeAnthropicService(props, new ObjectMapper());
    ReflectionTestUtils.setField(
        service, "anthropicUrl", "http://localhost:" + wireMock.port() + "/v1/messages");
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
}
