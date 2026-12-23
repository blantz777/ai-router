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
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static net.blantz.airouter.TestNet.LOOPBACK;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import java.net.http.HttpClient;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import net.blantz.airouter.config.LogCapture;
import net.blantz.airouter.registry.BackendEntry;
import net.blantz.airouter.registry.BackendRegistry;
import net.blantz.airouter.registry.BackendType;
import net.blantz.protocol.backend.ChatEvent;
import net.blantz.protocol.backend.ChatRequest;
import net.blantz.protocol.backend.ClientDisconnectedException;
import net.blantz.protocol.backend.Message;
import net.blantz.protocol.backend.PromptTooLongException;
import net.blantz.protocol.backend.Protocol;
import net.blantz.protocol.backend.ToolCall;
import net.blantz.protocol.backend.ToolSpec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("NativeToolService")
class NativeToolServiceTest {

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
            "ultra-code", url, BackendType.OLLAMA, "code", "", "c", "coder:27b", "30s", 32768);
    registry = mock(BackendRegistry.class);
    when(registry.findByRole("code")).thenReturn(Optional.of(code));
    when(registry.findByRole("plan")).thenReturn(Optional.empty());
    when(registry.resolve(anyString())).thenReturn(List.of());
    service =
        new NativeToolService(registry, true, "code", false, 4096, HttpClient.newHttpClient());
  }

  @AfterEach
  void tearDown() {
    ollama.stop();
  }

  private static ChatRequest request(final String model) throws Exception {
    final List<Message> conversation =
        List.of(
            Message.system("You are a coding agent."),
            Message.user("Fix it", List.of("QUJD")),
            Message.assistant(
                "",
                List.of(new ToolCall("c1", "Read", MAPPER.readTree("{\"file_path\":\"A.java\"}")))),
            Message.tool("c1", "Read", "class A {}"));
    return ChatRequest.builder(Protocol.ANTHROPIC, "Fix it").model(model).stream(true)
        .clientTools(
            List.of(new ToolSpec("Read", "Read a file", MAPPER.readTree("{\"type\":\"object\"}"))),
            conversation)
        .build();
  }

  private void stub(final String... lines) {
    ollama.stubFor(
        post(urlEqualTo("/api/chat"))
            .willReturn(aResponse().withStatus(200).withBody(String.join("\n", lines) + "\n")));
  }

  @Test
  @DisplayName("handles only tool-offering requests that are not side requests, when enabled")
  void handles() throws Exception {
    final NativeToolService off =
        new NativeToolService(registry, false, "code", false, 1, HttpClient.newHttpClient());
    final ChatRequest plain = ChatRequest.builder(Protocol.OPENAI, "hi").build();
    final ChatRequest structured =
        ChatRequest.builder(Protocol.ANTHROPIC, "t")
            .clientTools(request(null).tools(), List.of())
            .flag(ChatRequest.Flag.STRUCTURED_OUTPUT)
            .build();
    final ChatRequest auxiliary =
        ChatRequest.builder(Protocol.GEMINI, "t")
            .clientTools(request(null).tools(), List.of())
            .flag(ChatRequest.Flag.AUXILIARY)
            .build();
    assertAll(
        () -> assertTrue(service.handles(request(null))),
        () -> assertFalse(off.handles(request(null))),
        () -> assertFalse(service.handles(plain)),
        () -> assertFalse(service.handles(structured)),
        () -> assertFalse(service.handles(auxiliary)));
  }

  @Test
  @DisplayName("streams text, then the model's tool calls; sends tools, conversation and options")
  void toolCalls() throws Exception {
    stub(
        "{\"message\":{\"role\":\"assistant\",\"content\":\"Reading.\"},\"done\":false}",
        "",
        "{\"message\":{\"role\":\"assistant\",\"content\":\"\",\"tool_calls\":["
            + "{\"id\":\"call_9\",\"function\":{\"name\":\"Read\",\"arguments\":{\"file_path\":\"B.java\"}}},"
            + "{\"function\":{\"name\":\"Bash\",\"arguments\":\"oops\"}},"
            + "{\"function\":{\"name\":\"Glob\"}}]},\"done\":false}",
        "{\"message\":{\"role\":\"assistant\",\"content\":\"\"},\"done\":true,\"eval_count\":21,\"prompt_eval_count\":900}");

    service.answer(request(null), events::add);

    assertEquals(new ChatEvent.Text("Reading."), events.get(0));
    final ChatEvent.ToolCalls calls = assertInstanceOf(ChatEvent.ToolCalls.class, events.get(1));
    assertAll(
        () -> assertEquals(2, events.size()),
        () -> assertEquals(21, calls.outputTokens()),
        () -> assertEquals(900, calls.inputTokens()),
        () -> assertEquals("call_9", calls.calls().get(0).id()),
        () -> assertEquals("B.java", calls.calls().get(0).arguments().path("file_path").asText()),
        // Arguments that aren't an object, or aren't there, reach the client as an empty object.
        () -> assertEquals(MAPPER.createObjectNode(), calls.calls().get(1).arguments()),
        () -> assertEquals(MAPPER.createObjectNode(), calls.calls().get(2).arguments()));
    ollama.verify(
        postRequestedFor(urlEqualTo("/api/chat"))
            .withRequestBody(
                equalToJson(
                    """
                    {"model":"coder:27b","stream":true,"think":false,"truncate":false,
                     "options":{"num_ctx":32768,"num_predict":4096},
                     "tools":[{"type":"function","function":{"name":"Read","description":"Read a file",
                       "parameters":{"type":"object"}}}],
                     "messages":[
                       {"role":"system","content":"You are a coding agent."},
                       {"role":"user","content":"Fix it","images":["QUJD"]},
                       {"role":"assistant","content":"","tool_calls":[
                         {"function":{"name":"Read","arguments":{"file_path":"A.java"}}}]},
                       {"role":"tool","content":"class A {}","tool_name":"Read"}]}""")));
  }

  @Test
  @DisplayName("a plain answer ends with Done")
  void plainAnswer() throws Exception {
    stub(
        "{\"message\":{\"content\":\"All good.\"},\"done\":false}",
        "{\"message\":{\"content\":\"\"},\"done\":true}");
    service.answer(request(null), events::add);
    assertEquals(List.of(new ChatEvent.Text("All good."), new ChatEvent.Done(null)), events);
  }

  @Test
  @DisplayName("token counts are the final piece's; counts on an earlier piece aren't reported")
  void tokenCountsComeFromTheFinalPiece() throws Exception {
    stub(
        "{\"message\":{\"content\":\"a\"},\"done\":false,\"eval_count\":5,\"prompt_eval_count\":7}",
        "{\"message\":{\"content\":\"\"},\"done\":true}");
    service.answer(request(null), events::add);
    assertEquals(List.of(new ChatEvent.Text("a"), new ChatEvent.Done(null, null)), events);
  }

  @Test
  @DisplayName("a prompt over the window is still answered, with its real size reported")
  void overWindow() throws Exception {
    stub(
        "{\"message\":{\"content\":\"Done.\"},\"done\":false}",
        "{\"message\":{\"content\":\"\"},\"done\":true,\"eval_count\":3,\"prompt_eval_count\":40000}");
    service.answer(request(null), events::add);
    assertEquals(List.of(new ChatEvent.Text("Done."), new ChatEvent.Done(3, 40_000)), events);
  }

  @Test
  @DisplayName("the window warning is for a prompt over num_ctx only, not one that fills it")
  void theWindowWarningNeedsAnOverflow() throws Exception {
    final List<String> lines = new ArrayList<>();
    for (final int prompt : new int[] {100, 32_768, 32_769}) {
      ollama.resetAll();
      stub(
          "{\"message\":{\"content\":\"ok\"},\"done\":false}",
          "{\"message\":{\"content\":\"\"},\"done\":true,\"prompt_eval_count\":" + prompt + "}");
      try (LogCapture log = new LogCapture(NativeToolService.class)) {
        service.answer(request(null), events::add);
        lines.add(
            log.lines().stream().filter(l -> l.contains("over")).findFirst().orElse("no warning"));
      }
    }
    assertAll(
        () -> assertEquals("no warning", lines.get(0)),
        () -> assertEquals("no warning", lines.get(1)),
        () -> assertTrue(lines.get(2).contains("prompt of 32769 tokens"), lines.get(2)));
  }

  @Test
  @DisplayName("the call's duration is logged in milliseconds")
  void theDurationIsLogged() throws Exception {
    stub("{\"message\":{\"content\":\"ok\"},\"done\":true}");
    try (LogCapture log = new LogCapture(NativeToolService.class)) {
      service.answer(request(null), events::add);
      final String line =
          log.lines().stream().filter(l -> l.startsWith("NativeTools ←")).findFirst().orElseThrow();
      assertTrue(Long.parseLong(line.replaceAll(".* in (\\d+)ms$", "$1")) < 10_000, line);
    }
  }

  @Test
  @DisplayName("Ollama's refusal with both sizes is Anthropic's prompt-too-long")
  void promptTooLong() throws Exception {
    ollama.stubFor(
        post(urlEqualTo("/api/chat"))
            .willReturn(
                aResponse()
                    .withStatus(400)
                    .withBody(
                        "{\"error\":\"request (54508 tokens) exceeds the available context size"
                            + " (32768 tokens), try increasing it\"}")));
    final PromptTooLongException tooLong =
        assertThrows(
            PromptTooLongException.class, () -> service.answer(request(null), events::add));
    assertAll(
        () -> assertEquals(54_508, tooLong.promptTokens()),
        () -> assertEquals(32_768, tooLong.maxTokens()),
        () ->
            assertEquals("prompt is too long: 54508 tokens > 32768 maximum", tooLong.getMessage()));
  }

  @Test
  @DisplayName("model choice: role alias, a served model, else the default role")
  void target() throws Exception {
    final BackendEntry plan =
        new BackendEntry(
            "ultra-plan", code.url(), BackendType.OLLAMA, "plan", "", "p", "planner:35b", "30s", 0);
    final BackendEntry cloud =
        new BackendEntry(
            "groq", "http://x", BackendType.OPENAI, "brainiac", "k", "g", "llama", "30s");
    when(registry.findByRole("plan")).thenReturn(Optional.of(plan));
    when(registry.resolve("planner:35b")).thenReturn(List.of(plan));
    when(registry.resolve("other:7b")).thenReturn(List.of(plan));
    when(registry.resolve("llama")).thenReturn(List.of(cloud));
    when(registry.findByRole("brainiac")).thenReturn(Optional.of(cloud));
    final BackendEntry fast =
        new BackendEntry(
            "fast", code.url(), BackendType.OLLAMA, "fast", "", "f", "qwen3.5:4b", "30s", 4096);
    when(registry.findByRole("fast")).thenReturn(Optional.of(fast));
    // Were an alias or a blank name looked up as a model, the planner's backend would serve it.
    when(registry.resolve("coder")).thenReturn(List.of(plan));
    when(registry.resolve(" ")).thenReturn(List.of(plan));
    assertAll(
        () -> assertEquals(4096, service.target("fast").numCtx(), "a role's backend's own num_ctx"),
        () -> assertEquals("coder:27b", service.target("coder").model(), "an alias is no model"),
        () -> assertEquals("coder:27b", service.target(" ").model(), "a blank name is no model"),
        () -> assertEquals("planner:35b", service.target("Planner").model()),
        () -> assertEquals(32768, service.target("planner").numCtx(), "unset num_ctx → default"),
        () -> assertEquals("planner:35b", service.target("planner:35b").model()),
        () -> assertEquals(32768, service.target("other:7b").numCtx(), "non-primary model"),
        () -> assertEquals("other:7b", service.target("other:7b").model()),
        () -> assertEquals("coder:27b", service.target("llama").model(), "cloud models skipped"),
        () -> assertEquals("coder:27b", service.target(null).model()),
        () -> assertEquals("coder:27b", service.target("claude-sonnet-5-5").model()),
        () -> assertThrows(IllegalStateException.class, () -> service.target("brainiac")));
  }

  @Test
  @DisplayName("gpt-oss gets the client's reasoning effort as think (Ai-router#5)")
  void effortForGptOss() throws Exception {
    final ChatRequest request = request(null);
    final NativeToolService.Target gptOss =
        new NativeToolService.Target(code, "gpt-oss:120b", 32768);
    final NativeToolService.Target coder = new NativeToolService.Target(code, "coder:27b", 32768);
    final String[] seen = new String[3];

    net.blantz.airouter.effort.ReasoningEffort.during(
        "high",
        () -> {
          seen[0] = service.body(request, gptOss).path("think").asText();
          seen[1] = service.body(request, coder).path("think").asText();
        });
    seen[2] = service.body(request, gptOss).path("think").asText();

    assertAll(
        () -> assertEquals("high", seen[0]),
        () -> assertEquals("false", seen[1], "other models keep a Boolean"),
        () -> assertEquals("false", seen[2], "no effort asked for"));
  }

  @Test
  @DisplayName("a named model gets the context it is loaded with (Ai-router#8)")
  void namedModelsKeepTheirContext() {
    final BackendEntry fast =
        new BackendEntry(
            "fast", code.url(), BackendType.OLLAMA, "fast", "", "f", "qwen3.5:4b", "30s", 16384);
    when(registry.resolve(anyString())).thenReturn(List.of(code));
    when(registry.allBackends()).thenReturn(List.of(code, fast));
    service.setCompletionModel("qwen3-coder:latest", 8192);

    assertAll(
        () -> assertEquals(32768, service.target("coder:27b").numCtx(), "the backend's own model"),
        () -> assertEquals(16384, service.target("qwen3.5:4b").numCtx(), "another role's model"),
        () -> assertEquals(8192, service.target("qwen3-coder").numCtx(), "autocomplete's model"),
        () -> assertEquals(8192, service.target("qwen3-coder:latest").numCtx()),
        () -> assertEquals(32768, service.target("unknown:1b").numCtx(), "else the default"));
    service.setCompletionModel(null, 0);
    assertEquals(32768, service.target("qwen3-coder").numCtx(), "no completion model");

    // A backend that sets no num_ctx, or names no model, and a completion model with no num_ctx
    // say nothing about a model's context: the default stands.
    final BackendEntry unset =
        new BackendEntry("p", code.url(), BackendType.OLLAMA, "plan", "", "p", "plan:1b", "30s", 0);
    final BackendEntry noModel =
        new BackendEntry("n", code.url(), BackendType.OLLAMA, "x", "", "n", null, "30s", 0);
    when(registry.allBackends()).thenReturn(List.of(unset, noModel));
    service.setCompletionModel("plan:1b", 0);
    assertAll(
        () -> assertEquals(32768, service.numCtxOf("plan:1b", code)),
        () -> assertEquals(32768, service.numCtxOf("m", noModel)));

    when(registry.allBackends()).thenReturn(List.of());
    assertEquals(
        16384,
        service.numCtxOf("qwen3.5:4b", fast),
        "the serving backend's own model, whether or not the registry lists it");
  }

  @Test
  @DisplayName("errors name the context window when the conversation does not fit")
  void errors() throws Exception {
    ollama.stubFor(
        post(urlEqualTo("/api/chat"))
            .willReturn(
                aResponse()
                    .withStatus(400)
                    .withBody("{\"error\":\"input length exceeds the context length\"}")));
    final IllegalStateException tooLong =
        assertThrows(IllegalStateException.class, () -> service.answer(request(null), events::add));
    assertTrue(tooLong.getMessage().contains("num_ctx 32768"), tooLong.getMessage());

    ollama.resetAll();
    stub("{\"error\":\"model crashed\"}");
    final IllegalStateException inBand =
        assertThrows(IllegalStateException.class, () -> service.answer(request(null), events::add));
    assertTrue(inBand.getMessage().contains("model crashed"), inBand.getMessage());

    ollama.resetAll();
    ollama.stubFor(post(urlEqualTo("/api/chat")).willReturn(aResponse().withStatus(500)));
    assertTrue(
        assertThrows(IllegalStateException.class, () -> service.answer(request(null), events::add))
            .getMessage()
            .contains("HTTP 500"));

    ollama.resetAll();
    ollama.stubFor(
        post(urlEqualTo("/api/chat")).willReturn(aResponse().withStatus(502).withBody("not json")));
    assertTrue(
        assertThrows(IllegalStateException.class, () -> service.answer(request(null), events::add))
            .getMessage()
            .contains("not json"));
  }

  private String refusedWith(final String detail) throws Exception {
    ollama.resetAll();
    ollama.stubFor(
        post(urlEqualTo("/api/chat"))
            .willReturn(aResponse().withStatus(400).withBody("{\"error\":\"" + detail + "\"}")));
    return assertThrows(
            IllegalStateException.class, () -> service.answer(request(null), events::add))
        .getMessage();
  }

  @Test
  @DisplayName("any of Ollama's wordings for an overflow names the window; other errors don't")
  void everyOverflowWordingNamesTheWindow() throws Exception {
    assertAll(
        () -> assertTrue(refusedWith("context window full").contains("num_ctx 32768")),
        () -> assertTrue(refusedWith("prompt too long").contains("num_ctx 32768")),
        () -> assertTrue(refusedWith("input exceeds limit").contains("num_ctx 32768")),
        () ->
            assertEquals(
                "Tool-calling model coder:27b failed: model crashed",
                refusedWith("model crashed")));
  }

  @Test
  @DisplayName("a client that goes away stops the call; a dead backend is an error")
  void disconnectAndDeadBackend() throws Exception {
    stub("{\"message\":{\"content\":\"x\"},\"done\":false}");
    assertThrows(
        ClientDisconnectedException.class,
        () ->
            service.answer(
                request(null),
                e -> {
                  throw new ClientDisconnectedException(new java.io.IOException("gone"));
                }));
    ollama.stop();
    assertThrows(IllegalStateException.class, () -> service.answer(request(null), events::add));
  }

  @Test
  @DisplayName("an interrupted call keeps the interrupt flag")
  void interrupted() throws Exception {
    stub("{\"message\":{\"content\":\"x\"},\"done\":true}");
    Thread.currentThread().interrupt();
    try {
      final JsonNode unused = MAPPER.createObjectNode();
      assertThrows(IllegalStateException.class, () -> service.answer(request(null), events::add));
      assertTrue(Thread.interrupted(), "interrupt flag restored " + unused);
    } finally {
      Thread.interrupted();
    }
  }
}
