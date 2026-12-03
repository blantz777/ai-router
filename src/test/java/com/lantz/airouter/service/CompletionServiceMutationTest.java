package com.lantz.airouter.service;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.lantz.airouter.TestNet.LOOPBACK;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.lantz.protocol.backend.ChatEvent;
import com.lantz.protocol.backend.CompletionRequest;
import com.lantz.protocol.backend.Protocol;
import java.net.http.HttpClient;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("CompletionService token counts and errors")
class CompletionServiceMutationTest {

  private WireMockServer ollama;
  private CompletionService service;
  private final List<ChatEvent> events = new ArrayList<>();

  @BeforeEach
  void setUp() {
    ollama =
        new WireMockServer(WireMockConfiguration.options().dynamicPort().bindAddress(LOOPBACK));
    ollama.start();
    service =
        new CompletionService(
            new CompletionService.Settings(
                "http://" + LOOPBACK + ":" + ollama.port(),
                "coder:30b",
                8192,
                "30m",
                128,
                0.2,
                "{prefix}",
                List.of(),
                10),
            HttpClient.newHttpClient());
  }

  @AfterEach
  void tearDown() {
    ollama.stop();
  }

  private static CompletionRequest request() {
    return new CompletionRequest(
        Protocol.OPENAI, "m", "x", null, null, null, List.of(), true, false);
  }

  private void stub(final int status, final String body) {
    ollama.stubFor(
        post(urlEqualTo("/api/generate"))
            .willReturn(aResponse().withStatus(status).withBody(body)));
  }

  @Test
  @DisplayName("eval_count counts only on the final chunk, and only when it is there")
  void evalCountFromDoneOnly() {
    stub(
        200,
        "{\"response\":\"a\",\"done\":false,\"eval_count\":5}\n"
            + "{\"response\":\"\",\"done\":true}\n");
    service.complete(request(), events::add);
    assertEquals(List.of(new ChatEvent.Text("a"), new ChatEvent.Done(null)), events);
  }

  @Test
  @DisplayName("an error status without a body names the status")
  void emptyErrorBody() {
    stub(503, "");
    assertEquals(
        "Completion model coder:30b failed: HTTP 503",
        assertThrows(IllegalStateException.class, () -> service.complete(request(), events::add))
            .getMessage());
  }
}
