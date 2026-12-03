package com.lantz.airouter.service;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.lantz.airouter.TestNet.LOOPBACK;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.lantz.airouter.registry.BackendEntry;
import com.lantz.airouter.registry.BackendRegistry;
import com.lantz.airouter.registry.BackendType;
import com.lantz.protocol.backend.ChatEvent;
import com.lantz.protocol.backend.ChatRequest;
import com.lantz.protocol.backend.Message;
import com.lantz.protocol.backend.Protocol;
import com.lantz.protocol.backend.ToolSpec;
import java.net.http.HttpClient;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("NativeToolService edge cases")
class NativeToolServiceMutationTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();

  private WireMockServer ollama;
  private BackendRegistry registry;
  private BackendEntry code;
  private NativeToolService service;
  private final List<ChatEvent> events = new ArrayList<>();

  @BeforeEach
  void setUp() {
    ollama =
        new WireMockServer(WireMockConfiguration.options().dynamicPort().bindAddress(LOOPBACK));
    ollama.start();
    final String url = "http://" + LOOPBACK + ":" + ollama.port();
    code =
        new BackendEntry(
            "code", url, BackendType.OLLAMA, "code", "", "c", "coder:27b", "30s", 4096);
    registry = mock(BackendRegistry.class);
    when(registry.findByRole("code")).thenReturn(Optional.of(code));
    when(registry.resolve(anyString())).thenReturn(List.of());
    service =
        new NativeToolService(registry, true, "code", false, 4096, HttpClient.newHttpClient());
  }

  @AfterEach
  void tearDown() {
    ollama.stop();
  }

  private static ChatRequest request() throws Exception {
    return ChatRequest.builder(Protocol.ANTHROPIC, "Fix it").stream(true)
        .clientTools(
            List.of(new ToolSpec("Read", "Read a file", MAPPER.readTree("{\"type\":\"object\"}"))),
            List.of(Message.user("Fix it", List.of())))
        .build();
  }

  private void stub(final String... lines) {
    ollama.stubFor(
        post(urlEqualTo("/api/chat"))
            .willReturn(aResponse().withStatus(200).withBody(String.join("\n", lines) + "\n")));
  }

  private String error(final String detail) throws Exception {
    ollama.resetAll();
    ollama.stubFor(
        post(urlEqualTo("/api/chat"))
            .willReturn(aResponse().withStatus(400).withBody("{\"error\":\"" + detail + "\"}")));
    return assertThrows(IllegalStateException.class, () -> service.answer(request(), events::add))
        .getMessage();
  }

  @Test
  @DisplayName("a role's backend sends its own num_ctx")
  void roleBackendNumCtx() {
    assertEquals(4096, service.target(null).numCtx());
  }

  @Test
  @DisplayName("a role alias wins over a served model of that name; a blank name is no model")
  void aliasBeatsServedModel() {
    final BackendEntry other =
        new BackendEntry("o", code.url(), BackendType.OLLAMA, "x", "", "o", "other", "30s", 0);
    when(registry.resolve("coder")).thenReturn(List.of(other));
    when(registry.resolve(" ")).thenReturn(List.of(other));
    assertAll(
        () -> assertEquals("coder:27b", service.target("coder").model()),
        () -> assertEquals("coder:27b", service.target(" ").model()));
  }

  @Test
  @DisplayName("the serving backend's own model gets its num_ctx even if no other has it")
  void servingBackendOwnModel() {
    when(registry.allBackends()).thenReturn(List.of());
    assertEquals(4096, service.numCtxOf("coder:27b", code));
  }

  @Test
  @DisplayName("a backend with no num_ctx, or a completion model with none, gives the default")
  void zeroNumCtxIsSkipped() {
    final BackendEntry unset =
        new BackendEntry("p", code.url(), BackendType.OLLAMA, "plan", "", "p", "plan:1b", "30s", 0);
    when(registry.allBackends()).thenReturn(List.of(unset));
    service.setCompletionModel("plan:1b", 0);
    assertEquals(32768, service.numCtxOf("plan:1b", code));
  }

  @Test
  @DisplayName("a backend with no default model is no match")
  void nullDefaultModel() {
    final BackendEntry noModel =
        new BackendEntry("n", code.url(), BackendType.OLLAMA, "x", "", "n", null, "30s", 0);
    when(registry.allBackends()).thenReturn(List.of(noModel));
    assertEquals(32768, service.numCtxOf("m", noModel));
  }

  @Test
  @DisplayName("tool calls without object arguments get an empty object")
  void argumentsDefault() throws Exception {
    stub(
        "{\"message\":{\"content\":\"\",\"tool_calls\":["
            + "{\"function\":{\"name\":\"A\"}},"
            + "{\"function\":{\"name\":\"B\",\"arguments\":\"oops\"}}]},\"done\":false}",
        "{\"message\":{\"content\":\"\"},\"done\":true}");
    service.answer(request(), events::add);
    final ChatEvent.ToolCalls calls = assertInstanceOf(ChatEvent.ToolCalls.class, events.get(0));
    assertAll(
        () -> assertTrue(calls.calls().get(0).arguments().isObject()),
        () -> assertTrue(calls.calls().get(1).arguments().isObject()));
  }

  @Test
  @DisplayName("token counts come only from the final chunk")
  void countsFromDoneChunkOnly() throws Exception {
    stub(
        "{\"message\":{\"content\":\"a\"},\"done\":false,\"eval_count\":5,\"prompt_eval_count\":7}",
        "{\"message\":{\"content\":\"\"},\"done\":true}");
    service.answer(request(), events::add);
    assertEquals(List.of(new ChatEvent.Text("a"), new ChatEvent.Done(null, null)), events);
  }

  @Test
  @DisplayName("each window-related word names the window; other errors don't")
  void errorWording() throws Exception {
    assertAll(
        () -> assertTrue(error("context window full").contains("num_ctx 4096")),
        () -> assertTrue(error("prompt too long").contains("num_ctx 4096")),
        () -> assertTrue(error("input exceeds limit").contains("num_ctx 4096")),
        () ->
            assertEquals(
                "Tool-calling model coder:27b failed: model crashed", error("model crashed")));
  }
}
