package com.lantz.airouter.provider;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.lantz.airouter.registry.BackendConfig;
import com.lantz.airouter.registry.BackendType;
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
    wireMock = new WireMockServer(WireMockConfiguration.options().dynamicPort());
    wireMock.start();
    baseUrl = "http://localhost:" + wireMock.port();
    service = new ProxyService();
  }

  @AfterEach
  void tearDown() {
    wireMock.stop();
  }

  private BackendConfig backend(BackendType type, String timeout) {
    return new BackendConfig(
        "be", baseUrl, type, "fast", "key123", "Backend", "default-model", timeout);
  }

  // ── OpenAI ────────────────────────────────────────────────────────────────

  @Test
  @DisplayName("OpenAI forward returns assistant content on 200")
  void openAiSuccess() {
    wireMock.stubFor(
        post(urlEqualTo("/chat/completions"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withBody(
                        "{\"choices\":[{\"message\":{\"content\":\"hello from openai\"}}]}")));

    String result = service.forward("hi", backend(BackendType.OPENAI, "30s"), "gpt-4", "sess1");

    assertEquals("hello from openai", result);
    wireMock.verify(
        postRequestedFor(urlEqualTo("/chat/completions"))
            .withHeader("Authorization", equalTo("Bearer key123"))
            .withHeader("Content-Type", equalTo("application/json")));
  }

  @Test
  @DisplayName("OpenAI forward throws on non-200")
  void openAiNon200() {
    wireMock.stubFor(
        post(urlEqualTo("/chat/completions"))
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
    BackendConfig dead =
        new BackendConfig(
            "dead", "http://localhost:1", BackendType.OPENAI, "fast", "k", "Dead", "m", "2s");
    RuntimeException ex =
        assertThrows(RuntimeException.class, () -> service.forward("hi", dead, "gpt-4", "s"));
    assertTrue(ex.getMessage().contains("OpenAI proxy"));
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
    BackendConfig dead =
        new BackendConfig(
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
    BackendConfig dead =
        new BackendConfig(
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
        post(urlEqualTo("/chat/completions"))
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
    wireMock.stubFor(
        post(urlEqualTo("/chat/completions"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withBody("{\"choices\":[{\"message\":{\"content\":\"ok\"}}]}")));

    String result = service.forward("hi", backend(BackendType.OPENAI, "120"), "gpt-4", "s");
    assertEquals("ok", result);
  }

  @Test
  @DisplayName("forward succeeds with a null timeout (falls back to default duration)")
  void timeoutNullFallsBack() {
    wireMock.stubFor(
        post(urlEqualTo("/chat/completions"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withBody("{\"choices\":[{\"message\":{\"content\":\"ok\"}}]}")));

    String result = service.forward("hi", backend(BackendType.OPENAI, null), "gpt-4", "s");
    assertEquals("ok", result);
  }
}
