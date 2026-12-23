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
package net.blantz.airouter.gate;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static net.blantz.airouter.TestNet.LOOPBACK;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import java.io.IOException;
import net.blantz.airouter.config.LocalConfig;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("BackgroundChat")
class BackgroundChatTest {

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
  @DisplayName(
      "sends both messages unstreamed with the fast options and nothing more, and reads the answer")
  void chats() throws Exception {
    final LocalConfig cfg = mock(LocalConfig.class);
    when(cfg.getDefaultModelUrl()).thenReturn("http://" + LOOPBACK + ":" + ollama.port());
    when(cfg.getDefaultModelName()).thenReturn("qwen-fast");
    final BackgroundChat chat = new BackgroundChat(cfg, 4096);
    chat.setNodeGates(NodeGates.ungated());
    ollama.stubFor(
        post(urlEqualTo("/api/chat"))
            .willReturn(aResponse().withBody("{\"message\":{\"content\":\"Hi.\"}}")));
    assertEquals("Hi.", chat.chat("sys", "user", 99));
    ollama.verify(
        postRequestedFor(urlEqualTo("/api/chat"))
            .withRequestBody(matchingJsonPath("$.messages[0].content", equalTo("sys")))
            .withRequestBody(matchingJsonPath("$.messages[1].content", equalTo("user")))
            .withRequestBody(matchingJsonPath("$.options.num_predict", equalTo("99")))
            .withRequestBody(matchingJsonPath("$.options.num_ctx", equalTo("4096"))));
    // A plain chat leaves the answer's shape and the sampling to the model's defaults.
    final JsonNode sent =
        new ObjectMapper()
            .readTree(ollama.getAllServeEvents().get(0).getRequest().getBodyAsString());
    assertFalse(sent.has("format"), sent.toString());
    assertFalse(sent.path("options").has("temperature"), sent.toString());
    ollama.stubFor(post(urlEqualTo("/api/chat")).willReturn(aResponse().withStatus(503)));
    assertThrows(IOException.class, () -> chat.chat("s", "u", 1));
  }

  @Test
  @DisplayName("can target another node and model")
  void otherModel() throws Exception {
    ollama.stubFor(
        post(urlEqualTo("/api/chat"))
            .willReturn(aResponse().withBody("{\"message\":{\"content\":\"Ok.\"}}")));
    final BackgroundChat chat =
        new BackgroundChat(
            "http://" + LOOPBACK + ":" + ollama.port(),
            "big",
            32768,
            java.time.Duration.ofSeconds(30));
    assertEquals("Ok.", chat.chat("s", "u", 5));
    ollama.verify(
        postRequestedFor(urlEqualTo("/api/chat"))
            .withRequestBody(matchingJsonPath("$.model", equalTo("big")))
            .withRequestBody(matchingJsonPath("$.options.num_ctx", equalTo("32768"))));
  }
}
