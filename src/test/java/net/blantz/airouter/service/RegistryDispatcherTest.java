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

import static net.blantz.airouter.service.RoutingFixture.cloudBackend;
import static net.blantz.airouter.service.RoutingFixture.ollamaBackend;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import java.util.List;
import net.blantz.airouter.TestTokenStream;
import net.blantz.airouter.config.LogCapture;
import net.blantz.airouter.registry.BackendEntry;
import net.blantz.airouter.registry.BackendType;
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

  // ── stream (Ai-router#20) ─────────────────────────────────────────────────

  private final java.util.List<String> pieces = new java.util.ArrayList<>();

  private void stream(String prompt, String model, String sid) {
    f.registry.stream(
        f.resolver.resolve(prompt, model, sid), sid, List.of(), List.of(), pieces::add);
  }

  @Test
  @DisplayName("stream: an agent-backed model streams through its category")
  void streamAgentBacked() {
    BackendEntry backend = ollamaBackend("coder-node", "qwen2.5-coder:7b", "code");
    when(f.backendRegistry.resolve("qwen2.5-coder:7b")).thenReturn(List.of(backend));
    when(f.coderAgent.code("s", "build it")).thenReturn(TestTokenStream.of("a", "b"));
    stream("build it", "qwen2.5-coder:7b", "s");
    assertEquals(List.of("a", "b"), pieces);
  }

  @Test
  @DisplayName("stream: a proxied Ollama model streams from its node with its own settings")
  void streamProxiedOllama() {
    FastStreamService fast = mock(FastStreamService.class);
    f.registry.setFastStream(fast);
    BackendEntry backend =
        new BackendEntry(
            "n", "http://n:11434", BackendType.OLLAMA, "fast", "", "N", "main:7b", "90s", 8192);
    when(f.backendRegistry.resolve("other:7b")).thenReturn(List.of(backend));
    when(f.backendRegistry.resolve("main:7b")).thenReturn(List.of(backend));
    when(fast.streamFrom(any(), eq("s"), any(), eq("hi"), any(), any()))
        .thenAnswer(
            inv -> {
              inv.<java.util.function.Consumer<String>>getArgument(5).accept("x");
              return 1;
            });
    stream("hi", "other:7b", "s");
    org.mockito.ArgumentCaptor<FastStreamService.Target> target =
        org.mockito.ArgumentCaptor.forClass(FastStreamService.Target.class);
    verify(fast).streamFrom(target.capture(), eq("s"), any(), eq("hi"), any(), any());
    assertEquals(
        new FastStreamService.Target("http://n:11434", "other:7b", null, "90s", null),
        target.getValue());
    assertEquals(List.of("x"), pieces);
    verifyNoInteractions(f.proxyService);
  }

  @Test
  @DisplayName("stream: a cloud model, or Ollama without the streamer, arrives in one piece")
  void streamOnePiece() {
    BackendEntry cloud = cloudBackend("groq", BackendType.OPENAI);
    when(f.backendRegistry.resolve("cloud-model")).thenReturn(List.of(cloud));
    when(f.proxyService.forward("hi", cloud, "cloud-model", "s")).thenReturn("whole");
    BackendEntry node = ollamaBackend("img-node", "qwen2.5:7b", "fast");
    when(f.backendRegistry.resolve("other:7b")).thenReturn(List.of(node));
    when(f.proxyService.forward("hi", node, "other:7b", "s")).thenReturn("also whole");
    stream("hi", "cloud-model", "s");
    stream("hi", "other:7b", "s");
    assertEquals(List.of("whole", "also whole"), pieces);
  }

  @Test
  @DisplayName("stream: a cloud model arrives in one piece even with the node streamer wired")
  void streamCloudModelNeverUsesTheNodeStreamer() {
    FastStreamService fast = mock(FastStreamService.class);
    f.registry.setFastStream(fast);
    BackendEntry cloud = cloudBackend("groq", BackendType.OPENAI);
    when(f.backendRegistry.resolve("cloud-model")).thenReturn(List.of(cloud));
    when(f.proxyService.forward("hi", cloud, "cloud-model", "s")).thenReturn("whole");
    stream("hi", "cloud-model", "s");
    assertEquals(List.of("whole"), pieces);
    verifyNoInteractions(fast);
  }

  @Test
  @DisplayName("stream: an unreachable backend before the first piece fails over; after, it fails")
  void streamFailover() {
    BackendEntry a = cloudBackend("a", BackendType.OPENAI);
    BackendEntry b = cloudBackend("b", BackendType.OPENAI);
    when(f.backendRegistry.resolve("m")).thenReturn(List.of(a, b));
    when(f.proxyService.forward("hi", a, "m", "s"))
        .thenThrow(new RuntimeException(new java.net.ConnectException("down")));
    when(f.proxyService.forward("hi", b, "m", "s")).thenReturn("from b");
    stream("hi", "m", "s");
    assertEquals(List.of("from b"), pieces);
    verify(f.backendRegistry).markUnhealthy("a");

    FastStreamService fast = mock(FastStreamService.class);
    f.registry.setFastStream(fast);
    BackendEntry node = ollamaBackend("n", "main:7b", "fast");
    when(f.backendRegistry.resolve("other:7b")).thenReturn(List.of(node, node));
    when(fast.streamFrom(any(), any(), any(), any(), any(), any()))
        .thenAnswer(
            inv -> {
              inv.<java.util.function.Consumer<String>>getArgument(5).accept("half");
              throw new IllegalStateException(new java.net.SocketTimeoutException("cut"));
            });
    assertThrows(IllegalStateException.class, () -> stream("hi", "other:7b", "s"));
    verify(fast, times(1)).streamFrom(any(), any(), any(), any(), any(), any());
  }

  @Test
  @DisplayName(
      "stream: every backend failing, or an image model, ends on the fast model with a note")
  void streamFallbacks() {
    BackendEntry a = cloudBackend("a", BackendType.OPENAI);
    when(f.backendRegistry.resolve("m")).thenReturn(List.of(a));
    when(f.proxyService.forward("hi", a, "m", "s")).thenThrow(new IllegalStateException("bad"));
    fastFallback("s", "hi", "fast says");
    stream("hi", "m", "s");
    assertEquals("fast says" + RegistryDispatcher.downgradeNote("m"), pieces.get(0));
    // The request's own failure says nothing about the backend's health.
    verify(f.backendRegistry, never()).markUnhealthy(anyString());

    BackendEntry img = ollamaBackend("img", "qwen2.5:7b", "fast");
    when(f.backendRegistry.resolve("x/flux2-klein:4b")).thenReturn(List.of(img));
    when(f.proxyService.forward("hi", img, "x/flux2-klein:4b", "s"))
        .thenThrow(new IllegalStateException("x/flux2-klein:4b does not support chat"));
    stream("hi", "x/flux2-klein:4b", "s");
    assertEquals("fast says" + RegistryDispatcher.imageOnlyNote("x/flux2-klein:4b"), pieces.get(1));

    when(f.backendRegistry.resolve("unknown")).thenReturn(List.of());
    stream("hi", "unknown", "s");
    assertEquals("fast says", pieces.get(2));
  }

  // ── what it logs ──────────────────────────────────────────────────────────

  private List<String> logged(final Runnable call) {
    try (LogCapture log = new LogCapture(RegistryDispatcher.class)) {
      call.run();
      return log.lines();
    }
  }

  private static boolean has(final List<String> lines, final String text) {
    return lines.stream().anyMatch(l -> l.contains(text));
  }

  @Test
  @DisplayName("a failed backend is logged as unreachable only when it could not be reached")
  void theLogSaysWhetherTheBackendWasUnreachable() {
    BackendEntry down = cloudBackend("down", BackendType.OPENAI);
    BackendEntry bad = cloudBackend("bad", BackendType.OPENAI);
    BackendEntry good = cloudBackend("good", BackendType.OPENAI);
    when(f.backendRegistry.resolve("m")).thenReturn(List.of(down, bad, good));
    when(f.proxyService.forward(any(), eq(down), any(), any()))
        .thenThrow(new RuntimeException(new java.net.ConnectException("refused")));
    when(f.proxyService.forward(any(), eq(bad), any(), any()))
        .thenThrow(new RuntimeException("prompt too long"));
    when(f.proxyService.forward(any(), eq(good), any(), any())).thenReturn("ok");

    final List<String> whole = logged(() -> dispatch("hi", "m", "s"));
    final List<String> streamed = logged(() -> stream("hi", "m", "s"));
    for (final List<String> lines : List.of(whole, streamed)) {
      assertAll(
          () ->
              assertTrue(
                  has(
                      lines,
                      "backend='down' failed for model='m' (unreachable, marked unhealthy),")),
          () -> assertTrue(has(lines, "backend='bad' failed for model='m', trying next")));
    }
  }

  @Test
  @DisplayName("falling back to FastAgent logs why: every backend failed, or none is registered")
  void theLogSaysWhyFastAgentAnswered() {
    BackendEntry bad = cloudBackend("bad", BackendType.OPENAI);
    when(f.backendRegistry.resolve("m")).thenReturn(List.of(bad));
    when(f.proxyService.forward(any(), eq(bad), any(), any()))
        .thenThrow(new RuntimeException("down"));
    when(f.backendRegistry.resolve("unknown")).thenReturn(List.of());
    BackendEntry img = ollamaBackend("img", "qwen2.5:7b", "fast");
    when(f.backendRegistry.resolve("flux")).thenReturn(List.of(img));
    when(f.proxyService.forward(any(), eq(img), eq("flux"), any()))
        .thenThrow(new RuntimeException("model flux does not support chat"));
    fastFallback("s", "hi", "fast says");

    final List<String> failed = logged(() -> dispatch("hi", "m", "s"));
    final List<String> unknown = logged(() -> dispatch("hi", "unknown", "s"));
    final List<String> image = logged(() -> dispatch("hi", "flux", "s"));
    assertAll(
        () -> assertTrue(has(failed, "all backends for model='m' failed")),
        () -> assertFalse(has(failed, "not in registry")),
        () -> assertFalse(has(unknown, "all backends")),
        () -> assertTrue(has(unknown, "model='unknown' not in registry")),
        () -> assertTrue(has(image, "does not support chat")),
        () -> assertFalse(has(image, "all backends")),
        () -> assertFalse(has(image, "not in registry")));
  }
}
