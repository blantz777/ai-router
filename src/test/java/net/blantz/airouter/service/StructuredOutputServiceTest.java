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
package net.blantz.airouter.service;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static net.blantz.airouter.TestNet.LOOPBACK;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import net.blantz.airouter.config.LocalConfig;
import net.blantz.airouter.config.LogCapture;
import net.blantz.airouter.feedback.RequestTrace;
import net.blantz.airouter.gate.NodeGates;
import net.blantz.airouter.registry.BackendEntry;
import net.blantz.airouter.registry.BackendRegistry;
import net.blantz.airouter.registry.BackendType;
import net.blantz.protocol.backend.ChatEvent;
import net.blantz.protocol.backend.ChatRequest;
import net.blantz.protocol.backend.ChatTurn;
import net.blantz.protocol.backend.Protocol;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("StructuredOutputService")
class StructuredOutputServiceTest {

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
        .rawBody(body == null ? null : M.readTree(body))
        .history(List.of(new ChatTurn("user", "earlier"), new ChatTurn("assistant", "ok")), true)
        .build();
  }

  private static BackendEntry backend(final String url, final BackendType type) {
    return new BackendEntry(
        "id", url, type, "plan", "", "label", "planner-model", "45s", 8192, 0, List.of());
  }

  @Test
  @DisplayName("format: each protocol's way of asking for JSON")
  void formats() throws Exception {
    assertEquals(
        "{\"type\":\"object\"}",
        StructuredOutputService.format(
                req(
                    Protocol.OPENAI,
                    "m",
                    "{\"response_format\":{\"type\":\"json_schema\",\"json_schema\":{\"schema\":{\"type\":\"object\"}}}}"))
            .orElseThrow()
            .toString());
    assertEquals(
        "json",
        StructuredOutputService.format(
                req(Protocol.OPENAI, "m", "{\"response_format\":{\"type\":\"json_object\"}}"))
            .orElseThrow()
            .asText());
    assertTrue(
        StructuredOutputService.format(
                req(Protocol.OPENAI, "m", "{\"response_format\":{\"type\":\"text\"}}"))
            .isEmpty());
    assertTrue(
        StructuredOutputService.format(
                req(Protocol.OPENAI, "m", "{\"response_format\":{\"type\":\"json_schema\"}}"))
            .isEmpty());
    assertEquals(
        "{\"type\":\"object\"}",
        StructuredOutputService.format(
                req(
                    Protocol.ANTHROPIC,
                    "m",
                    "{\"output_config\":{\"format\":{\"type\":\"json_schema\",\"schema\":{\"type\":\"object\"}}}}"))
            .orElseThrow()
            .toString());
    assertEquals(
        "json",
        StructuredOutputService.format(
                req(
                    Protocol.ANTHROPIC,
                    "m",
                    "{\"output_config\":{\"format\":{\"type\":\"json\"}}}"))
            .orElseThrow()
            .asText());
    assertTrue(StructuredOutputService.format(req(Protocol.ANTHROPIC, "m", "{}")).isEmpty());
    assertTrue(
        StructuredOutputService.format(
                req(Protocol.ANTHROPIC, "m", "{\"output_config\":{\"format\":null}}"))
            .isEmpty());
    assertEquals(
        "{\"type\":\"object\"}",
        StructuredOutputService.format(
                req(Protocol.OLLAMA, "m", "{\"format\":{\"type\":\"object\"}}"))
            .orElseThrow()
            .toString());
    assertEquals(
        "json",
        StructuredOutputService.format(req(Protocol.OLLAMA, "m", "{\"format\":\"json\"}"))
            .orElseThrow()
            .asText());
    assertTrue(StructuredOutputService.format(req(Protocol.OLLAMA, "m", "{}")).isEmpty());
    assertTrue(StructuredOutputService.format(req(Protocol.GEMINI, "m", "{}")).isEmpty());
    assertTrue(StructuredOutputService.format(req(Protocol.OPENAI, "m", null)).isEmpty());
  }

  @Test
  @DisplayName("target: a local role or served model, else the fast model; never a cloud alias")
  void targets() {
    when(registry.findByRole("plan"))
        .thenReturn(Optional.of(backend("http://p", BackendType.OLLAMA)));
    when(registry.findByRole("brainiac"))
        .thenReturn(Optional.of(backend("http://cloud", BackendType.OPENAI)));
    when(registry.resolve("llama3:8b"))
        .thenReturn(List.of(backend("http://n", BackendType.OLLAMA)));
    when(registry.resolve("gpt-5")).thenReturn(List.of(backend("http://c", BackendType.OPENAI)));
    assertEquals("planner-model", service.target("planner").orElseThrow().model());
    assertEquals("qwen-fast", service.target("brainiac").orElseThrow().model());
    assertEquals("qwen-fast", service.target("coder").orElseThrow().model());
    assertEquals("qwen-fast", service.target("auto").orElseThrow().model());
    assertTrue(service.target("groq").isEmpty());
    assertTrue(service.target("vision").isEmpty());
    assertEquals("llama3:8b", service.target("llama3:8b").orElseThrow().model());
    assertEquals("http://n", service.target("llama3:8b").orElseThrow().url());
    assertTrue(service.target("gpt-5").isEmpty());
    assertEquals("qwen-fast", service.target("claude-sonnet-5-5").orElseThrow().model());
    assertEquals("qwen-fast", service.target(null).orElseThrow().model());
  }

  @Test
  @DisplayName("answers with Ollama's format, the client's system text and turns, and its counts")
  void answers() throws Exception {
    ollama.stubFor(
        post(urlEqualTo("/api/chat"))
            .willReturn(
                aResponse()
                    .withBody(
                        "{\"message\":{\"content\":\"{\\\"title\\\":\\\"Hi\\\"}\"},"
                            + "\"prompt_eval_count\":30,\"eval_count\":5}")));
    final ChatRequest r =
        req(
            Protocol.ANTHROPIC,
            "claude-x",
            "{\"system\":[{\"type\":\"text\",\"text\":\"Write a title.\"}],\"max_tokens\":99,"
                + "\"output_config\":{\"format\":{\"type\":\"json_schema\",\"schema\":{\"type\":\"object\"}}}}");
    assertTrue(service.handles(r));
    final List<ChatEvent> events = new ArrayList<>();
    service.setNodeGates(NodeGates.ungated());
    service.answer(r, events::add);
    assertEquals(new ChatEvent.Text("{\"title\":\"Hi\"}"), events.get(0));
    assertEquals(new ChatEvent.Done(5, 30), events.get(1));
    ollama.verify(
        postRequestedFor(urlEqualTo("/api/chat"))
            .withRequestBody(matchingJsonPath("$.model", equalTo("qwen-fast")))
            .withRequestBody(matchingJsonPath("$.format.type", equalTo("object")))
            .withRequestBody(matchingJsonPath("$.stream", equalTo("false")))
            .withRequestBody(matchingJsonPath("$.options.num_predict", equalTo("99")))
            .withRequestBody(matchingJsonPath("$.options.num_ctx", equalTo("16384")))
            .withRequestBody(matchingJsonPath("$.messages[0].content", equalTo("Write a title.")))
            .withRequestBody(matchingJsonPath("$.messages[1].content", equalTo("earlier")))
            .withRequestBody(matchingJsonPath("$.messages[2].role", equalTo("assistant")))
            .withRequestBody(matchingJsonPath("$.messages[3].content", equalTo("Extract it"))));
    assertFalse(service.handles(req(Protocol.ANTHROPIC, "claude-x", "{}")));
  }

  @Test
  @DisplayName("the log names the format asked for: json, or a schema")
  void theLogNamesTheFormat() throws Exception {
    ollama.stubFor(
        post(urlEqualTo("/api/chat"))
            .willReturn(aResponse().withBody("{\"message\":{\"content\":\"{}\"}}")));
    service.setNodeGates(NodeGates.ungated());
    try (LogCapture log = new LogCapture(StructuredOutputService.class)) {
      service.answer(req(Protocol.OLLAMA, "m", "{\"format\":\"json\"}"), e -> {});
      service.answer(req(Protocol.OLLAMA, "m", "{\"format\":{\"type\":\"object\"}}"), e -> {});
      final List<String> lines =
          log.lines().stream().filter(l -> l.startsWith("StructuredOutput →")).toList();
      assertEquals(2, lines.size());
      assertTrue(lines.get(0).endsWith("format=json"), lines.get(0));
      assertTrue(lines.get(1).endsWith("format=schema"), lines.get(1));
    }
  }

  @Test
  @DisplayName("a failure or an interrupt is an error")
  void failures() throws Exception {
    ollama.stubFor(post(urlEqualTo("/api/chat")).willReturn(aResponse().withStatus(500)));
    final ChatRequest r = req(Protocol.OLLAMA, "fast", "{\"format\":\"json\"}");
    assertThrows(IllegalStateException.class, () -> service.answer(r, e -> {}));
    final NodeGates gates = mock(NodeGates.class);
    when(gates.acquire(anyString(), anyString(), any())).thenThrow(new InterruptedException());
    service.setNodeGates(gates);
    assertThrows(IllegalStateException.class, () -> service.answer(r, e -> {}));
    assertTrue(Thread.interrupted());
  }

  @Test
  @DisplayName("system text, token limits and timeouts")
  void details() throws Exception {
    assertEquals(
        "Be terse.",
        StructuredOutputService.system(req(Protocol.ANTHROPIC, "m", "{\"system\":\"Be terse.\"}")));
    assertEquals(
        "A\nBC",
        StructuredOutputService.system(
            req(
                Protocol.OPENAI,
                "m",
                "{\"messages\":[{\"role\":\"system\",\"content\":\"A\"},"
                    + "{\"role\":\"system\",\"content\":[{\"type\":\"text\",\"text\":\"B\"},"
                    + "{\"type\":\"text\",\"text\":\"C\"}]},{\"role\":\"user\",\"content\":\"u\"}]}")));
    final JsonNode none = M.readTree("{}");
    assertEquals(
        StructuredOutputService.DEFAULT_MAX_TOKENS, StructuredOutputService.maxTokens(none));
    assertEquals(
        50, StructuredOutputService.maxTokens(M.readTree("{\"max_completion_tokens\":50}")));
    assertEquals(
        StructuredOutputService.MAX_TOKENS,
        StructuredOutputService.maxTokens(M.readTree("{\"options\":{\"num_predict\":99999}}")));
    assertEquals(
        StructuredOutputService.DEFAULT_MAX_TOKENS,
        StructuredOutputService.maxTokens(M.readTree("{\"max_tokens\":0}")));
    // A backend timeout that isn't "Ns" falls back to two minutes; the call still works.
    when(registry.findByRole("plan"))
        .thenReturn(
            Optional.of(
                new BackendEntry(
                    "p",
                    url,
                    BackendType.OLLAMA,
                    "plan",
                    "",
                    "l",
                    "pm",
                    "PT1M",
                    4096,
                    0,
                    List.of())));
    ollama.stubFor(
        post(urlEqualTo("/api/chat"))
            .willReturn(aResponse().withBody("{\"message\":{\"content\":\"{}\"}}")));
    final List<ChatEvent> events = new ArrayList<>();
    service.answer(req(Protocol.OLLAMA, "planner", "{\"format\":\"json\"}"), events::add);
    assertEquals(new ChatEvent.Done(null, null), events.get(1));
    final List<ChatEvent> more = new ArrayList<>();
    when(registry.findByRole("plan"))
        .thenReturn(
            Optional.of(
                new BackendEntry(
                    "p",
                    url,
                    BackendType.OLLAMA,
                    "plan",
                    "",
                    "l",
                    "pm",
                    null,
                    4096,
                    0,
                    List.of())));
    service.answer(req(Protocol.OLLAMA, "planner", "{\"format\":\"json\"}"), more::add);
    assertEquals(2, more.size());
  }

  @Test
  @DisplayName("JSON asked of a cloud model is not ours to answer")
  void jsonAskedOfACloudModelIsNotHandled() throws Exception {
    assertFalse(service.handles(req(Protocol.OLLAMA, "groq", "{\"format\":\"json\"}")));
  }

  @Test
  @DisplayName("a schema without the json_schema type, or Ollama's format on Gemini, is no JSON")
  void aFormatNeedsItsOwnProtocol() throws Exception {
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
  void noModelNamedIsTheFastModel() {
    when(registry.resolve(""))
        .thenReturn(
            List.of(
                new BackendEntry("c", "http://c", BackendType.OPENAI, "x", "", "c", "g", "30s")));
    assertEquals("qwen-fast", service.target(null).orElseThrow().model());
  }

  @Test
  @DisplayName("messages carry no empty system message, and a user turn stays the user's")
  void messagesCarryNoEmptySystemMessage() throws Exception {
    final ChatRequest request =
        ChatRequest.builder(Protocol.OLLAMA, "Extract it")
            .model("m")
            .rawBody(M.readTree("{}"))
            .history(List.of(new ChatTurn("user", "earlier")), true)
            .build();
    final ArrayNode messages = service.messages(request);
    assertEquals(
        "[{\"role\":\"user\",\"content\":\"earlier\"},{\"role\":\"user\",\"content\":\"Extract it\"}]",
        messages.toString());
  }

  @Test
  @DisplayName("a token limit that isn't a number is ignored")
  void aTextualTokenLimitIsIgnored() throws Exception {
    assertEquals(
        StructuredOutputService.DEFAULT_MAX_TOKENS,
        StructuredOutputService.maxTokens(M.readTree("{\"max_tokens\":\"50\"}")));
  }

  @Test
  @DisplayName("the answering model is traced")
  void theAnsweringModelIsTraced() throws Exception {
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
  void theBackendsTimeoutApplies() throws Exception {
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
