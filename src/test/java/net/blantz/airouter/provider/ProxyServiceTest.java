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
package net.blantz.airouter.provider;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static net.blantz.airouter.TestNet.LOOPBACK;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import net.blantz.airouter.config.LogCapture;
import net.blantz.airouter.gate.GateProperties;
import net.blantz.airouter.gate.NodeGate;
import net.blantz.airouter.gate.NodeGates;
import net.blantz.airouter.gate.Priority;
import net.blantz.airouter.registry.BackendEntry;
import net.blantz.airouter.registry.BackendType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("ProxyService")
class ProxyServiceTest {

  private WireMockServer wireMock;
  private String baseUrl;
  private ProxyService service;

  @BeforeEach
  void setUp() {
    wireMock =
        new WireMockServer(WireMockConfiguration.options().dynamicPort().bindAddress(LOOPBACK));
    wireMock.start();
    baseUrl = "http://" + LOOPBACK + ":" + wireMock.port();
    service = new ProxyService();
  }

  @AfterEach
  void tearDown() {
    wireMock.stop();
  }

  private BackendEntry backend(BackendType type, String timeout) {
    return new BackendEntry(
        "be", baseUrl, type, "fast", "key123", "Backend", "default-model", timeout);
  }

  // ── OpenAI ────────────────────────────────────────────────────────────────

  @Test
  @DisplayName("OpenAI forward returns assistant content on 200")
  void openAiSuccess() {
    wireMock.stubFor(
        post(urlEqualTo("/v1/chat/completions"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withBody(
                        "{\"choices\":[{\"message\":{\"content\":\"hello from openai\"}}]}")));

    String result = service.forward("hi", backend(BackendType.OPENAI, "30s"), "gpt-4", "sess1");

    assertEquals("hello from openai", result);
    wireMock.verify(
        postRequestedFor(urlEqualTo("/v1/chat/completions"))
            .withHeader("Authorization", equalTo("Bearer key123"))
            .withHeader("Content-Type", equalTo("application/json")));
  }

  @Test
  @DisplayName("OpenAI forward throws on non-200")
  void openAiNon200() {
    wireMock.stubFor(
        post(urlEqualTo("/v1/chat/completions"))
            .willReturn(aResponse().withStatus(429).withBody("rate limited")));

    RuntimeException ex =
        assertThrows(
            RuntimeException.class,
            () -> service.forward("hi", backend(BackendType.OPENAI, "30s"), "gpt-4", "s"));
    assertTrue(ex.getMessage().contains("429"));
  }

  @Test
  @DisplayName("OpenAI forward wraps IO failure (unreachable backend)")
  void openAiIoFailure() {
    BackendEntry dead =
        new BackendEntry(
            "dead", "http://localhost:1", BackendType.OPENAI, "fast", "k", "Dead", "m", "2s");
    RuntimeException ex =
        assertThrows(RuntimeException.class, () -> service.forward("hi", dead, "gpt-4", "s"));
    assertTrue(ex.getMessage().contains("OpenAI proxy"));
  }

  @Test
  @DisplayName("each forward is logged with the milliseconds it took, not a clock reading")
  void forwardsAreLoggedWithTheTimeTheyTook() throws Exception {
    wireMock.stubFor(
        post(urlEqualTo("/v1/chat/completions"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withBody("{\"choices\":[{\"message\":{\"content\":\"hi\"}}]}")));
    final com.fasterxml.jackson.databind.node.ObjectNode body =
        new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode();
    body.putArray("messages");
    try (LogCapture log = new LogCapture(ProxyService.class)) {
      service.forward("hi", backend(BackendType.OPENAI, "30s"), "gpt-4", "s");
      service.forwardRawOpenAi(body, backend(BackendType.OPENAI, "30s"));
      final java.util.List<String> timed =
          log.lines().stream().filter(l -> l.contains("responded in")).toList();
      assertEquals(2, timed.size(), log.lines().toString());
      for (final String line : timed) {
        final java.util.regex.Matcher m =
            java.util.regex.Pattern.compile("responded in (-?\\d+)ms").matcher(line);
        assertTrue(m.find(), line);
        assertTrue(Long.parseLong(m.group(1)) >= 0 && Long.parseLong(m.group(1)) < 10_000, line);
      }
    }
  }

  // ── Anthropic ───────────────────────────────────────────────────────────

  @Test
  @DisplayName("Anthropic forward returns text content on 200")
  void anthropicSuccess() {
    wireMock.stubFor(
        post(urlEqualTo("/v1/messages"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withBody("{\"content\":[{\"type\":\"text\",\"text\":\"hi from claude\"}]}")));

    String result =
        service.forward("hi", backend(BackendType.ANTHROPIC, "60s"), "claude-3", "sess2");

    assertEquals("hi from claude", result);
    wireMock.verify(
        postRequestedFor(urlEqualTo("/v1/messages"))
            .withHeader("x-api-key", equalTo("key123"))
            .withHeader("anthropic-version", equalTo("2023-06-01")));
  }

  @Test
  @DisplayName("Anthropic forward throws on non-200")
  void anthropicNon200() {
    wireMock.stubFor(
        post(urlEqualTo("/v1/messages")).willReturn(aResponse().withStatus(500).withBody("boom")));

    RuntimeException ex =
        assertThrows(
            RuntimeException.class,
            () -> service.forward("hi", backend(BackendType.ANTHROPIC, "60s"), "claude-3", "s"));
    assertTrue(ex.getMessage().contains("500"));
  }

  @Test
  @DisplayName("Anthropic forward wraps IO failure")
  void anthropicIoFailure() {
    BackendEntry dead =
        new BackendEntry(
            "dead", "http://localhost:1", BackendType.ANTHROPIC, "fast", "k", "Dead", "m", "2s");
    RuntimeException ex =
        assertThrows(RuntimeException.class, () -> service.forward("hi", dead, "claude-3", "s"));
    assertTrue(ex.getMessage().contains("Anthropic proxy"));
  }

  // ── Ollama ────────────────────────────────────────────────────────────────

  @Test
  @DisplayName("Ollama forward returns message content on 200")
  void ollamaSuccess() {
    wireMock.stubFor(
        post(urlEqualTo("/api/chat"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withBody("{\"message\":{\"content\":\"ollama says hi\"}}")));

    String result = service.forward("hi", backend(BackendType.OLLAMA, "120s"), "llama3.2", "sess3");

    assertEquals("ollama says hi", result);
  }

  @Test
  @DisplayName("Ollama forward throws on non-200")
  void ollamaNon200() {
    wireMock.stubFor(
        post(urlEqualTo("/api/chat"))
            .willReturn(aResponse().withStatus(404).withBody("not found")));

    RuntimeException ex =
        assertThrows(
            RuntimeException.class,
            () -> service.forward("hi", backend(BackendType.OLLAMA, "120s"), "llama3.2", "s"));
    assertTrue(ex.getMessage().contains("404"));
  }

  @Test
  @DisplayName("Ollama forward wraps IO failure")
  void ollamaIoFailure() {
    BackendEntry dead =
        new BackendEntry(
            "dead", "http://localhost:1", BackendType.OLLAMA, "fast", "", "Dead", "m", "2s");
    RuntimeException ex =
        assertThrows(RuntimeException.class, () -> service.forward("hi", dead, "llama3.2", "s"));
    assertTrue(ex.getMessage().contains("Ollama proxy"));
  }

  // ── Gemini (unsupported) ──────────────────────────────────────────────────

  @Test
  @DisplayName("Gemini forward throws UnsupportedOperationException")
  void geminiUnsupported() {
    assertThrows(
        UnsupportedOperationException.class,
        () -> service.forward("hi", backend(BackendType.GEMINI, "60s"), "gemini-2.0", "s"));
  }

  // ── parseDuration branches ────────────────────────────────────────────────

  @Test
  @DisplayName("forward succeeds with a non-numeric 's' timeout (falls back to default duration)")
  void timeoutNonNumericFallsBack() {
    wireMock.stubFor(
        post(urlEqualTo("/v1/chat/completions"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withBody("{\"choices\":[{\"message\":{\"content\":\"ok\"}}]}")));

    String result = service.forward("hi", backend(BackendType.OPENAI, "abcs"), "gpt-4", "s");
    assertEquals("ok", result);
  }

  @Test
  @DisplayName("forward succeeds with a non-'s' timeout (falls back to default duration)")
  void timeoutNoSuffixFallsBack() {
    // The answer takes longer than a second: "12" is not read as 1 second with a unit after it.
    wireMock.stubFor(
        post(urlEqualTo("/v1/chat/completions"))
            .willReturn(
                okJson("{\"choices\":[{\"message\":{\"content\":\"ok\"}}]}").withFixedDelay(1500)));

    String result = service.forward("hi", backend(BackendType.OPENAI, "12"), "gpt-4", "s");
    assertEquals("ok", result);

    com.fasterxml.jackson.databind.JsonNode raw =
        service.forwardRawChat(
            new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode(),
            backend(BackendType.OPENAI, "12"),
            "m");
    assertEquals("ok", raw.path("choices").path(0).path("message").path("content").asText());
  }

  @Test
  @DisplayName("forward succeeds with a null timeout (falls back to default duration)")
  void timeoutNullFallsBack() {
    wireMock.stubFor(
        post(urlEqualTo("/v1/chat/completions"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withBody("{\"choices\":[{\"message\":{\"content\":\"ok\"}}]}")));

    String result = service.forward("hi", backend(BackendType.OPENAI, null), "gpt-4", "s");
    assertEquals("ok", result);
  }

  // ── forwardRawOpenAi ──────────────────────────────────────────────────────

  @Test
  @DisplayName("forwardRawOpenAi forwards the body verbatim with the backend's real model name")
  void forwardRawOpenAiSuccess() throws Exception {
    wireMock.stubFor(
        post(urlEqualTo("/v1/chat/completions"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withBody("{\"choices\":[{\"message\":{\"content\":\"a red square\"}}]}")));

    com.fasterxml.jackson.databind.ObjectMapper mapper =
        new com.fasterxml.jackson.databind.ObjectMapper();
    com.fasterxml.jackson.databind.node.ObjectNode body = mapper.createObjectNode();
    body.put("model", "vision");
    body.putArray("messages");

    BackendEntry backend =
        new BackendEntry(
            "vision1",
            baseUrl,
            BackendType.OLLAMA,
            "vision",
            "",
            "Vision",
            "qwen3.6:35b-mlx",
            "60s");

    com.fasterxml.jackson.databind.JsonNode result = service.forwardRawOpenAi(body, backend);

    assertEquals(
        "a red square", result.path("choices").path(0).path("message").path("content").asText());
    wireMock.verify(
        postRequestedFor(urlEqualTo("/v1/chat/completions"))
            .withRequestBody(matchingJsonPath("$.model", equalTo("qwen3.6:35b-mlx")))
            .withRequestBody(matchingJsonPath("$.reasoning_effort", equalTo("none"))));
  }

  @Test
  @DisplayName("forwardRawOpenAi keeps a reasoning_effort the client set itself")
  void forwardRawOpenAiKeepsClientReasoningEffort() throws Exception {
    wireMock.stubFor(
        post(urlEqualTo("/v1/chat/completions"))
            .willReturn(aResponse().withStatus(200).withBody("{\"choices\":[{\"message\":{}}]}")));

    com.fasterxml.jackson.databind.ObjectMapper mapper =
        new com.fasterxml.jackson.databind.ObjectMapper();
    com.fasterxml.jackson.databind.node.ObjectNode body = mapper.createObjectNode();
    body.put("model", "vision");
    body.put("reasoning_effort", "high");
    body.putArray("messages");

    BackendEntry backend =
        new BackendEntry(
            "vision1",
            baseUrl,
            BackendType.OLLAMA,
            "vision",
            "",
            "Vision",
            "qwen3.6:35b-mlx",
            "60s");

    service.forwardRawOpenAi(body, backend);

    wireMock.verify(
        postRequestedFor(urlEqualTo("/v1/chat/completions"))
            .withRequestBody(matchingJsonPath("$.reasoning_effort", equalTo("high"))));
  }

  @Test
  @DisplayName("forwardRawOpenAi throws on non-200")
  void forwardRawOpenAiNon200() {
    wireMock.stubFor(
        post(urlEqualTo("/v1/chat/completions"))
            .willReturn(aResponse().withStatus(500).withBody("vision backend down")));

    com.fasterxml.jackson.databind.ObjectMapper mapper =
        new com.fasterxml.jackson.databind.ObjectMapper();
    com.fasterxml.jackson.databind.node.ObjectNode body = mapper.createObjectNode();
    body.put("model", "vision");

    BackendEntry backend =
        new BackendEntry(
            "vision1", baseUrl, BackendType.OLLAMA, "vision", "", "Vision", "qwen2.5vl:7b", "60s");

    RuntimeException ex =
        assertThrows(RuntimeException.class, () -> service.forwardRawOpenAi(body, backend));
    assertTrue(ex.getMessage().contains("500"));
  }

  @Test
  @DisplayName("forwardRawOpenAi wraps IO failure")
  void forwardRawOpenAiIoFailure() {
    com.fasterxml.jackson.databind.ObjectMapper mapper =
        new com.fasterxml.jackson.databind.ObjectMapper();
    com.fasterxml.jackson.databind.node.ObjectNode body = mapper.createObjectNode();
    body.put("model", "vision");

    BackendEntry dead =
        new BackendEntry(
            "dead", "http://localhost:1", BackendType.OLLAMA, "vision", "", "Dead", "m", "2s");

    RuntimeException ex =
        assertThrows(RuntimeException.class, () -> service.forwardRawOpenAi(body, dead));
    assertTrue(ex.getMessage().contains("Raw multimodal passthrough"));
  }

  @Test
  @DisplayName("OpenAI forward: timeout keeps HttpTimeoutException as the cause (failover sees it)")
  void openAiTimeout() {
    wireMock.stubFor(
        post(urlEqualTo("/v1/chat/completions"))
            .willReturn(okJson("{\"choices\":[]}").withFixedDelay(2500)));
    RuntimeException ex =
        assertThrows(
            RuntimeException.class,
            () -> service.forward("q", backend(BackendType.OPENAI, "1s"), "m", "s"));
    assertTrue(ex.getMessage().contains("timed out"), ex.getMessage());
    assertTrue(ex.getCause() instanceof java.net.http.HttpTimeoutException);
  }

  @Test
  @DisplayName("Anthropic forward: malformed body and empty answer are errors")
  void anthropicMalformedAndEmpty() {
    wireMock.stubFor(post(urlEqualTo("/v1/messages")).willReturn(okJson("{bad")));
    assertTrue(
        assertThrows(
                RuntimeException.class,
                () -> service.forward("q", backend(BackendType.ANTHROPIC, "5s"), "m", "s"))
            .getMessage()
            .contains("malformed response body"));

    wireMock.stubFor(
        post(urlEqualTo("/v1/messages"))
            .willReturn(okJson("{\"content\":[{\"type\":\"thinking\"}]}")));
    assertTrue(
        assertThrows(
                RuntimeException.class,
                () -> service.forward("q", backend(BackendType.ANTHROPIC, "5s"), "m", "s"))
            .getMessage()
            .contains("no answer text"));
  }

  @Test
  @DisplayName("Ollama forward keeps the 'does not support chat' message for image-only models")
  void ollamaImageOnlyMessage() {
    wireMock.stubFor(
        post(urlEqualTo("/api/chat"))
            .willReturn(
                aResponse()
                    .withStatus(400)
                    .withBody("{\"error\":\"\\\"x/flux2-klein:4b\\\" does not support chat\"}")));
    RuntimeException ex =
        assertThrows(
            RuntimeException.class,
            () -> service.forward("q", backend(BackendType.OLLAMA, "5s"), "m", "s"));
    assertTrue(ex.getMessage().contains("does not support chat"), ex.getMessage());
  }

  // ── cloud gate ────────────────────────────────────────────────────────────

  @Test
  @DisplayName("with the cloud gate off, LAN backends still answer and cloud ones are refused")
  void cloudGate(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
    final net.blantz.airouter.cloud.CloudProperties props =
        new net.blantz.airouter.cloud.CloudProperties();
    props.setLogFile(dir.resolve("cloud.jsonl").toString());
    service.setCloudGate(
        new net.blantz.airouter.cloud.CloudGate(
            props, new com.fasterxml.jackson.databind.ObjectMapper()));

    wireMock.stubFor(
        post(urlEqualTo("/v1/chat/completions"))
            .willReturn(okJson("{\"choices\":[{\"message\":{\"content\":\"lan\"}}]}")));
    wireMock.stubFor(
        post(urlEqualTo("/api/chat")).willReturn(okJson("{\"message\":{\"content\":\"ollama\"}}")));
    assertEquals("lan", service.forward("hi", backend(BackendType.OPENAI, "5s"), "m", "s"));
    assertEquals("ollama", service.forward("hi", backend(BackendType.OLLAMA, "5s"), "m", "s"));

    for (BackendType type :
        new BackendType[] {BackendType.OPENAI, BackendType.ANTHROPIC, BackendType.OLLAMA}) {
      final BackendEntry cloud =
          new BackendEntry("c", "https://8.8.8.8", type, "fast", "k", "Cloud", "m", "2s");
      final RuntimeException e =
          assertThrows(RuntimeException.class, () -> service.forward("hi", cloud, "m", "s"));
      assertTrue(e.getMessage().contains("cloud calls are off"), type + ": " + e.getMessage());
    }
    final BackendEntry cloudVision =
        new BackendEntry("v", "https://8.8.8.8", BackendType.OPENAI, "vision", "", "V", "m", "2s");
    final com.fasterxml.jackson.databind.node.ObjectNode body =
        new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode();
    final RuntimeException e =
        assertThrows(RuntimeException.class, () -> service.forwardRawOpenAi(body, cloudVision));
    assertTrue(e.getMessage().contains("cloud calls are off"), e.getMessage());
  }

  @Test
  @DisplayName("forwardRawChat sends the whole body to the backend's model, unstreamed, as is")
  void forwardRawChat() {
    wireMock.stubFor(
        post(urlEqualTo("/v1/chat/completions"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withBody("{\"choices\":[{\"message\":{\"content\":\"Title\"}}]}")));
    com.fasterxml.jackson.databind.node.ObjectNode body =
        new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode();
    body.put("model", "apple").put("stream", true).put("reasoning_effort", "high");
    body.putArray("messages").addObject().put("role", "system").put("content", "Title it");
    body.putObject("response_format").put("type", "json_schema");
    BackendEntry apple =
        new BackendEntry(
            "apple-defiant",
            baseUrl,
            BackendType.OPENAI,
            "apple",
            "",
            "Apple",
            "system",
            "30s",
            0,
            4096,
            java.util.List.of("system"));

    com.fasterxml.jackson.databind.JsonNode out = service.forwardRawChat(body, apple, "system");

    assertEquals("Title", out.path("choices").get(0).path("message").path("content").asText());
    wireMock.verify(
        postRequestedFor(urlEqualTo("/v1/chat/completions"))
            .withRequestBody(matchingJsonPath("$.model", equalTo("system")))
            .withRequestBody(matchingJsonPath("$.stream", equalTo("false")))
            .withRequestBody(matchingJsonPath("$.messages[0].role", equalTo("system")))
            .withRequestBody(matchingJsonPath("$.response_format.type", equalTo("json_schema")))
            .withRequestBody(notMatching(".*reasoning_effort.*")));
    // The caller's body is left as it was.
    assertEquals("apple", body.path("model").asText());
  }

  // ── the node's line ───────────────────────────────────────────────────────

  @Test
  @DisplayName("the vision passthrough waits in the node's line as vision, a raw chat as a chat")
  void passthroughsWaitAtTheirPriority() throws Exception {
    wireMock.stubFor(post(urlEqualTo("/v1/chat/completions")).willReturn(okJson("{}")));
    final GateProperties properties = new GateProperties();
    final GateProperties.OllamaNode node = new GateProperties.OllamaNode();
    node.setUrl(baseUrl);
    properties.getOllama().put("test", node);
    final NodeGates gates = new NodeGates(properties, null);
    service.setNodeGates(gates);
    final NodeGate gate = gates.gate("test").orElseThrow();
    final BackendEntry backend = backend(BackendType.OPENAI, "30s");
    final com.fasterxml.jackson.databind.node.ObjectNode body =
        new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode();

    assertEquals(
        Priority.VISION,
        priorityWaitedAt(gate, "default-model", () -> service.forwardRawOpenAi(body, backend)));
    assertEquals(
        Priority.INTERACTIVE,
        priorityWaitedAt(gate, "chat", () -> service.forwardRawChat(body, backend, "chat")));
  }

  /** Holds the model's slot, starts the call, and says at which priority it waits for the slot. */
  private static Priority priorityWaitedAt(
      final NodeGate gate, final String model, final Runnable call) throws Exception {
    final Thread caller = new Thread(call);
    Priority waited = null;
    try (NodeGate.Permit held = gate.acquire(model, Priority.INTERACTIVE)) {
      caller.start();
      final long deadline = System.nanoTime() + java.time.Duration.ofSeconds(10).toNanos();
      while (gate.queued(model) == 0 && System.nanoTime() < deadline) Thread.sleep(10);
      for (final Priority priority : Priority.values()) {
        if (gate.waiting(model, priority) == 1) waited = priority;
      }
    }
    caller.join(10_000);
    return waited;
  }
}
