package com.lantz.airouter.art;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static com.lantz.airouter.TestNet.LOOPBACK;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.lantz.airouter.registry.BackendEntry;
import com.lantz.airouter.registry.BackendHealthMonitor;
import com.lantz.airouter.registry.BackendRegistry;
import com.lantz.airouter.registry.BackendType;
import com.lantz.airouter.registry.ModelWarmupService;
import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("ArtSwap")
class ArtSwapTest {

  private final ArtProperties props = new ArtProperties();
  private final ArtServer server = mock(ArtServer.class);
  private final BackendRegistry registry = mock(BackendRegistry.class);
  private final BackendHealthMonitor monitor = mock(BackendHealthMonitor.class);
  private final ModelWarmupService warmup = mock(ModelWarmupService.class);
  private WireMockServer ollama;
  private String url;
  private BackendEntry strong;
  private BackendEntry fast;
  private ArtSwap swap;

  @BeforeEach
  void setUp() {
    ollama =
        new WireMockServer(WireMockConfiguration.options().dynamicPort().bindAddress(LOOPBACK));
    ollama.start();
    url = "http://" + LOOPBACK + ":" + ollama.port();
    ollama.stubFor(post("/api/generate").willReturn(okJson("{\"done\":true}")));
    strong = backend("ultra-strong", "big");
    fast = backend("ultra-fast", "small");
    when(registry.allBackends()).thenReturn(List.of(strong, backend("other", "kept"), fast));
    props.setSwapBackends(List.of("ultra-strong", "ultra-fast"));
    props.setUnloadUrl(url);
    props.setUnloadModel("flux");
    swap =
        new ArtSwap(
            props,
            server,
            registry,
            monitor,
            warmup,
            HttpClient.newHttpClient(),
            Clock.fixed(Instant.parse("2026-12-11T00:00:00Z"), ZoneOffset.UTC));
  }

  @AfterEach
  void tearDown() {
    ollama.stop();
  }

  private BackendEntry backend(final String id, final String model) {
    return new BackendEntry(id, url, BackendType.OLLAMA, "role", "", id, model, "60s");
  }

  private void verifyUnloaded(final int times, final String model) {
    ollama.verify(
        times,
        postRequestedFor(urlEqualTo("/api/generate"))
            .withRequestBody(matchingJsonPath("$.model", equalTo(model)))
            .withRequestBody(matchingJsonPath("$.keep_alive", equalTo("0"))));
  }

  @Test
  @DisplayName("the first picture unloads every swap backend's model and the image model, once")
  void unloadsOnce() {
    assertEquals(List.of(), new ArtProperties().getSwapBackends());
    assertEquals(Duration.ofMinutes(10), new ArtProperties().getReleaseAfter());

    swap.begin();
    swap.begin();

    assertTrue(swap.holding());
    verify(monitor, times(1)).hold(url, "big");
    verify(monitor, times(1)).hold(url, "small");
    verify(monitor, never()).hold(url, "kept");
    verify(monitor, never()).hold(url, "flux");
    verifyUnloaded(1, "big");
    verifyUnloaded(1, "small");
    verifyUnloaded(1, "flux");
    verifyUnloaded(0, "kept");
  }

  @Test
  @DisplayName("the backends' models come back once the art server holds no model; not the image")
  void releases() {
    when(server.loaded()).thenReturn(Optional.of(true));
    swap.begin();
    swap.end();
    swap.release();
    assertTrue(swap.holding());

    when(server.loaded()).thenReturn(Optional.of(false));
    swap.release();

    assertFalse(swap.holding());
    verify(monitor).resume(url, "big");
    verify(monitor).resume(url, "small");
    verify(warmup).rewarm(strong);
    verify(warmup).rewarm(fast);
    verify(warmup, times(2)).rewarm(any());
    swap.release();
    verify(warmup, times(2)).rewarm(any());
  }

  @Test
  @DisplayName("a model something else still holds (a song being made) is not loaded again")
  void leavesAModelStillHeld() {
    when(monitor.held(url, "big")).thenReturn(true);
    when(server.loaded()).thenReturn(Optional.of(false));
    swap.begin();
    swap.end();
    swap.release();

    assertFalse(swap.holding());
    verify(monitor).resume(url, "big");
    verify(warmup, never()).rewarm(strong);
    verify(warmup).rewarm(fast);
  }

  @Test
  @DisplayName("the models stay out while a picture is in flight")
  void heldWhileInFlight() {
    when(server.loaded()).thenReturn(Optional.of(false));
    swap.begin();
    swap.begin();
    swap.end();
    swap.release();
    assertTrue(swap.holding());
    verify(warmup, never()).rewarm(any());
  }

  @Test
  @DisplayName(
      "with no swap backends the image model alone is unloaded, and nothing is loaded again")
  void imageOnly() {
    props.setSwapBackends(List.of());
    when(server.loaded()).thenReturn(Optional.empty());
    swap.begin();
    assertTrue(swap.holding());
    verifyUnloaded(1, "flux");
    swap.end();
    swap.release();
    assertFalse(swap.holding());
    verifyNoInteractions(monitor, warmup);
    swap.begin();
    verifyUnloaded(2, "flux");
  }

  @Test
  @DisplayName("without an image model's server or name only the backends are unloaded")
  void backendsOnly() {
    props.setUnloadUrl(" ");
    swap.begin();
    props.setUnloadUrl(url);
    props.setUnloadModel("");
    swap.end();
    when(server.loaded()).thenReturn(Optional.of(false));
    swap.release();
    swap.begin();
    verifyUnloaded(2, "big");
    verifyUnloaded(0, "flux");
  }

  @Test
  @DisplayName("nothing to unload: nothing happens")
  void nothing() {
    props.setSwapBackends(List.of("nobody"));
    props.setUnloadModel("");
    swap.begin();
    swap.end();
    swap.release();
    assertFalse(swap.holding());
    verifyNoInteractions(monitor, warmup, server);
    ollama.verify(0, postRequestedFor(urlEqualTo("/api/generate")));
  }

  @Test
  @DisplayName("the Spring constructor builds a working swap")
  void springConstructor() {
    final ArtSwap built = new ArtSwap(props, server, registry, monitor, warmup);
    built.begin();
    assertTrue(built.holding());
    ollama.verify(3, postRequestedFor(urlEqualTo("/api/generate")).withoutHeader("Upgrade"));
  }
}
