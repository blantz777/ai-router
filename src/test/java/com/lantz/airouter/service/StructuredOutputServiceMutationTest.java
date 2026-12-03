package com.lantz.airouter.service;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.lantz.airouter.TestNet.LOOPBACK;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.lantz.airouter.config.LocalConfig;
import com.lantz.airouter.feedback.RequestTrace;
import com.lantz.airouter.registry.BackendEntry;
import com.lantz.airouter.registry.BackendRegistry;
import com.lantz.airouter.registry.BackendType;
import com.lantz.protocol.backend.ChatRequest;
import com.lantz.protocol.backend.ChatTurn;
import com.lantz.protocol.backend.Protocol;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("StructuredOutputService edge cases")
class StructuredOutputServiceMutationTest {

  private static WireMockServer ollama;
  private static final ObjectMapper M = new ObjectMapper();

  private final BackendRegistry registry = mock(BackendRegistry.class);
  private final LocalConfig local = mock(LocalConfig.class);
  private StructuredOutputService service;
  private String url;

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

  @BeforeEach
  void setUp() {
    ollama.resetAll();
    url = "http://" + LOOPBACK + ":" + ollama.port();
    when(local.getDefaultModelUrl()).thenReturn(url);
    when(local.getDefaultModelName()).thenReturn("qwen-fast");
    when(local.getDefaultModelTimeout()).thenReturn("30s");
    when(registry.findByRole(anyString())).thenReturn(Optional.empty());
    when(registry.resolve(anyString())).thenReturn(List.of());
    service = new StructuredOutputService(registry, local, 16384);
  }

  private static ChatRequest req(final Protocol p, final String model, final String body)
      throws Exception {
    return ChatRequest.builder(p, "Extract it")
        .model(model)
        .rawBody(M.readTree(body))
        .history(List.of(new ChatTurn("user", "earlier")), true)
        .build();
  }

  @Test
  @DisplayName("JSON asked for a cloud model is not ours")
  void cloudTargetNotHandled() throws Exception {
    assertFalse(service.handles(req(Protocol.OLLAMA, "groq", "{\"format\":\"json\"}")));
  }

  @Test
  @DisplayName("a schema without the json_schema type, or Ollama's format on Gemini, is no JSON")
  void formatNeedsItsProtocol() throws Exception {
    assertAll(
        () ->
            assertTrue(
                StructuredOutputService.format(
                        req(
                            Protocol.OPENAI,
                            "m",
                            "{\"response_format\":{\"type\":\"text\","
                                + "\"json_schema\":{\"schema\":{\"type\":\"object\"}}}}"))
                    .isEmpty()),
        () ->
            assertTrue(
                StructuredOutputService.format(req(Protocol.GEMINI, "m", "{\"format\":\"json\"}"))
                    .isEmpty()));
  }

  @Test
  @DisplayName("no model named is the fast model, never a lookup of the empty name")
  void blankHintIsFast() {
    when(registry.resolve(""))
        .thenReturn(
            List.of(
                new BackendEntry("c", "http://c", BackendType.OPENAI, "x", "", "c", "g", "30s")));
    assertEquals("qwen-fast", service.target(null).orElseThrow().model());
  }

  @Test
  @DisplayName("messages: no empty system message; a user turn stays the user's")
  void messages() throws Exception {
    final ArrayNode messages = service.messages(req(Protocol.OLLAMA, "m", "{}"));
    assertEquals(
        "[{\"role\":\"user\",\"content\":\"earlier\"},{\"role\":\"user\",\"content\":\"Extract it\"}]",
        messages.toString());
  }

  @Test
  @DisplayName("a token limit that isn't a number is ignored")
  void textualMaxTokens() throws Exception {
    assertEquals(
        StructuredOutputService.DEFAULT_MAX_TOKENS,
        StructuredOutputService.maxTokens(M.readTree("{\"max_tokens\":\"50\"}")));
  }

  @Test
  @DisplayName("the answering model is traced")
  void tracesModel() throws Exception {
    ollama.stubFor(
        post(urlEqualTo("/api/chat"))
            .willReturn(aResponse().withBody("{\"message\":{\"content\":\"{}\"}}")));
    final String[] seen = new String[1];
    RequestTrace.during(
        null,
        "s",
        "OLLAMA",
        "fast",
        () -> {
          try {
            service.answer(req(Protocol.OLLAMA, "fast", "{\"format\":\"json\"}"), e -> {});
          } catch (Exception e) {
            throw new IllegalStateException(e);
          }
          seen[0] = RequestTrace.seen().model();
        });
    assertEquals("qwen-fast", seen[0]);
  }

  @Test
  @DisplayName("the backend's timeout applies")
  void backendTimeout() throws Exception {
    when(local.getDefaultModelTimeout()).thenReturn("1s");
    ollama.stubFor(
        post(urlEqualTo("/api/chat"))
            .willReturn(
                aResponse().withFixedDelay(2500).withBody("{\"message\":{\"content\":\"{}\"}}")));
    assertThrows(
        IllegalStateException.class,
        () -> service.answer(req(Protocol.OLLAMA, "fast", "{\"format\":\"json\"}"), e -> {}));
  }
}
