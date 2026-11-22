package com.lantz.airouter.service;

import static com.lantz.airouter.service.RoutingFixture.cloudBackend;
import static com.lantz.airouter.service.RoutingFixture.ollamaBackend;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.lantz.airouter.TestTokenStream;
import com.lantz.airouter.registry.BackendEntry;
import com.lantz.airouter.registry.BackendType;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
@DisplayName("RegistryDispatcher")
class RegistryDispatcherTest {

  private final RoutingFixture f = new RoutingFixture();

  @BeforeEach
  void setUp() {
    f.build();
  }

  private String dispatch(String prompt, String model, String sid) {
    return f.registry.dispatch(f.resolver.resolve(prompt, model, sid), sid);
  }

  private void fastFallback(String sid, String prompt, String reply) {
    when(f.localConfig.getDefaultModelName()).thenReturn("qwen2.5:7b");
    when(f.fastAgent.chat(eq(sid), eq(prompt))).thenReturn(reply);
  }

  @Test
  @DisplayName("primary Ollama model routes through the backend's specialist agent")
  void ollamaPrimaryModelUsesAgent() {
    BackendEntry backend = ollamaBackend("coder-node", "qwen2.5-coder:7b", "code");
    when(f.backendRegistry.resolve("qwen2.5-coder:7b")).thenReturn(List.of(backend));
    when(f.coderAgent.code("sess-b1", "build it")).thenReturn(TestTokenStream.of("agent code out"));

    assertAll(
        () -> assertEquals("agent code out", dispatch("build it", "qwen2.5-coder:7b", "sess-b1")),
        () -> verify(f.coderAgent).code("sess-b1", "build it"),
        () -> verifyNoInteractions(f.proxyService));
  }

  @Test
  @DisplayName("secondary Ollama model forwards via ProxyService")
  void ollamaSecondaryModelForwards() {
    BackendEntry backend = ollamaBackend("img-node", "qwen2.5:7b", "fast");
    when(f.backendRegistry.resolve("x/flux2-klein:4b")).thenReturn(List.of(backend));
    when(f.proxyService.forward("make art", backend, "x/flux2-klein:4b", "sess-b2"))
        .thenReturn("proxied");
    assertEquals("proxied", dispatch("make art", "x/flux2-klein:4b", "sess-b2"));
  }

  @Test
  @DisplayName("cloud backend forwards via ProxyService, even when it names the model")
  void cloudBackendForwards() {
    BackendEntry backend = cloudBackend("groq", BackendType.OPENAI);
    when(f.backendRegistry.resolve("cloud-model")).thenReturn(List.of(backend));
    when(f.proxyService.forward("hi", backend, "cloud-model", "sess-b3")).thenReturn("cloud reply");
    assertEquals("cloud reply", dispatch("hi", "cloud-model", "sess-b3"));
  }

  @Test
  @DisplayName("a decision without a model hint is forwarded, never sent to an agent")
  void nullHintForwards() {
    BackendEntry backend = ollamaBackend("n", "m", "code");
    when(f.backendRegistry.resolve(null)).thenReturn(List.of(backend));
    when(f.proxyService.forward("hi", backend, null, "s")).thenReturn("proxied");
    assertEquals("proxied", dispatch("hi", null, "s"));
  }

  @Test
  @DisplayName("unreachable backend is marked unhealthy and the next candidate is tried")
  void failoverToNextBackend() {
    BackendEntry bad = cloudBackend("bad", BackendType.OPENAI);
    BackendEntry good = cloudBackend("good", BackendType.OPENAI);
    when(f.backendRegistry.resolve("cloud-model")).thenReturn(List.of(bad, good));
    when(f.proxyService.forward(any(), eq(bad), any(), any()))
        .thenThrow(new RuntimeException("network error", new java.net.ConnectException("refused")));
    when(f.proxyService.forward(any(), eq(good), any(), any())).thenReturn("second backend ok");

    assertAll(
        () -> assertEquals("second backend ok", dispatch("hi", "cloud-model", "sess-b4")),
        () -> verify(f.backendRegistry).markUnhealthy("bad"));
  }

  @Test
  @DisplayName("all backends failing falls back to FastAgent; a request failure is not unhealthy")
  void allBackendsFailFallbackFast() {
    BackendEntry bad = cloudBackend("bad", BackendType.OPENAI);
    when(f.backendRegistry.resolve("cloud-model")).thenReturn(List.of(bad));
    when(f.proxyService.forward(any(), any(), any(), any()))
        .thenThrow(new RuntimeException("down"));
    fastFallback("sess-b5", "hi", "fast fallback");

    assertAll(
        () ->
            assertEquals(
                "fast fallback" + RegistryDispatcher.downgradeNote("cloud-model"),
                dispatch("hi", "cloud-model", "sess-b5")),
        () -> assertTrue(RegistryDispatcher.downgradeNote("m").contains("fast model answered")),
        () -> verify(f.backendRegistry, never()).markUnhealthy(anyString()));
  }

  @Test
  @DisplayName("image-only model error appends an explanatory note to the FastAgent reply")
  void imageOnlyErrorAppendsNote() {
    BackendEntry backend = ollamaBackend("img", "qwen2.5:7b", "fast");
    BackendEntry other = ollamaBackend("img2", "qwen2.5:7b", "fast");
    when(f.backendRegistry.resolve("flux-image")).thenReturn(List.of(backend, other));
    when(f.proxyService.forward(any(), eq(backend), eq("flux-image"), any()))
        .thenThrow(new RuntimeException("model flux-image does not support chat"));
    fastFallback("sess-b6", "hello", "here is a chat reply");

    String result = dispatch("hello", "flux-image", "sess-b6");
    assertAll(
        () -> assertTrue(result.startsWith("here is a chat reply")),
        () -> assertTrue(result.endsWith(RegistryDispatcher.imageOnlyNote("flux-image"))),
        () -> assertTrue(result.contains("image-generation model")),
        () -> verify(f.proxyService, never()).forward(any(), eq(other), any(), any()),
        () -> verify(f.backendRegistry, never()).markUnhealthy(anyString()));
  }

  @Test
  @DisplayName("backend failure with null exception message is treated as a normal failure")
  void nullMessageExceptionNotImageOnly() {
    BackendEntry backend = cloudBackend("nullmsg", BackendType.OPENAI);
    when(f.backendRegistry.resolve("cloud-model")).thenReturn(List.of(backend));
    when(f.proxyService.forward(any(), any(), any(), any()))
        .thenThrow(new RuntimeException((String) null));
    fastFallback("sess-bn", "hi", "fast after null err");

    assertAll(
        () ->
            assertEquals(
                "fast after null err" + RegistryDispatcher.downgradeNote("cloud-model"),
                dispatch("hi", "cloud-model", "sess-bn")),
        () -> verify(f.backendRegistry, never()).markUnhealthy(anyString()));
  }

  @Test
  @DisplayName("a non-connectivity failure tries the next candidate without marking unhealthy")
  void requestFailureTriesNextWithoutUnhealthy() {
    BackendEntry bad = cloudBackend("bad", BackendType.OPENAI);
    BackendEntry good = cloudBackend("good", BackendType.OPENAI);
    when(f.backendRegistry.resolve("cloud-model")).thenReturn(List.of(bad, good));
    when(f.proxyService.forward(any(), eq(bad), any(), any()))
        .thenThrow(new RuntimeException("prompt too long"));
    when(f.proxyService.forward(any(), eq(good), any(), any())).thenReturn("second ok");

    assertAll(
        () -> assertEquals("second ok", dispatch("hi", "cloud-model", "sess-b7")),
        () -> verify(f.backendRegistry, never()).markUnhealthy(anyString()));
  }

  @Test
  @DisplayName("empty candidate list routes to FastAgent")
  void emptyCandidatesFastAgent() {
    when(f.backendRegistry.resolve("unknown")).thenReturn(List.of());
    fastFallback("sess-b7", "hi", "default fast");
    assertEquals("default fast", dispatch("hi", "unknown", "sess-b7"));
  }

  @Test
  @DisplayName("isConnectivityFailure detects connectivity errors directly and via the cause chain")
  void connectivityFailureDetection() {
    assertAll(
        () -> assertTrue(RegistryDispatcher.isConnectivityFailure(new java.net.ConnectException())),
        () ->
            assertTrue(
                RegistryDispatcher.isConnectivityFailure(new java.net.NoRouteToHostException())),
        () ->
            assertTrue(
                RegistryDispatcher.isConnectivityFailure(new java.net.UnknownHostException())),
        () ->
            assertTrue(
                RegistryDispatcher.isConnectivityFailure(new java.net.SocketTimeoutException())),
        () ->
            assertTrue(
                RegistryDispatcher.isConnectivityFailure(
                    new java.net.http.HttpTimeoutException("t"))),
        () ->
            assertTrue(
                RegistryDispatcher.isConnectivityFailure(
                    new java.nio.channels.ClosedChannelException())),
        () ->
            assertTrue(
                RegistryDispatcher.isConnectivityFailure(
                    new dev.langchain4j.exception.TimeoutException("t"))),
        () ->
            assertTrue(
                RegistryDispatcher.isConnectivityFailure(
                    new RuntimeException(
                        "outer",
                        new IllegalStateException(
                            "mid", new java.net.SocketTimeoutException("read"))))),
        () ->
            assertFalse(
                RegistryDispatcher.isConnectivityFailure(
                    new RuntimeException("x", new IllegalStateException("y")))),
        () -> assertFalse(RegistryDispatcher.isConnectivityFailure(null)));
  }
}
