package com.lantz.airouter.service;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.lantz.airouter.TestNet.LOOPBACK;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import java.time.Duration;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("BackgroundChat request body")
class BackgroundChatMutationTest {

  private static WireMockServer ollama;

  @BeforeAll
  static void start() {
    ollama =
        new WireMockServer(WireMockConfiguration.options().dynamicPort().bindAddress(LOOPBACK));
    ollama.start();
  }

  @AfterAll
  static void stop() {
    ollama.stop();
  }

  @Test
  @DisplayName("a plain chat sends neither a format nor a temperature")
  void noFormatNoTemperature() throws Exception {
    ollama.stubFor(
        post(urlEqualTo("/api/chat"))
            .willReturn(aResponse().withBody("{\"message\":{\"content\":\"Ok.\"}}")));
    final BackgroundChat chat =
        new BackgroundChat(
            "http://" + LOOPBACK + ":" + ollama.port(), "m", 1024, Duration.ofSeconds(10));
    assertEquals("Ok.", chat.chat("s", "u", 5));
    final JsonNode body =
        new ObjectMapper()
            .readTree(ollama.getAllServeEvents().get(0).getRequest().getBodyAsString());
    assertFalse(body.has("format"), body.toString());
    assertFalse(body.path("options").has("temperature"), body.toString());
  }
}
