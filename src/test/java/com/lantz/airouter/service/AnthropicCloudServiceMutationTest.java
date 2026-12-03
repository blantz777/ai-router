package com.lantz.airouter.service;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.notContaining;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.lantz.airouter.TestNet.LOOPBACK;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import java.net.http.HttpClient;
import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("AnthropicCloudService without an effort")
class AnthropicCloudServiceMutationTest {

  private WireMockServer wireMock;

  @BeforeEach
  void setUp() {
    wireMock =
        new WireMockServer(WireMockConfiguration.options().dynamicPort().bindAddress(LOOPBACK));
    wireMock.start();
  }

  @AfterEach
  void tearDown() {
    wireMock.stop();
  }

  @Test
  @DisplayName("no effort configured omits output_config")
  void nullEffort() {
    final AnthropicCloudService service =
        new AnthropicCloudService(
            "test-key",
            "claude-sonnet-5-5",
            "http://" + LOOPBACK + ":" + wireMock.port(),
            16000,
            null,
            Duration.ofSeconds(10),
            new ObjectMapper(),
            HttpClient.newHttpClient());
    wireMock.stubFor(
        post(urlEqualTo("/v1/messages"))
            .willReturn(
                aResponse()
                    .withHeader("Content-Type", "application/json")
                    .withBody("{\"content\":[{\"type\":\"text\",\"text\":\"ok\"}]}")));
    assertEquals("ok", service.generate("Hello"));
    wireMock.verify(
        postRequestedFor(urlEqualTo("/v1/messages"))
            .withRequestBody(notContaining("output_config")));
  }
}
