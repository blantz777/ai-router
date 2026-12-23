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
package net.blantz.airouter.art;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static net.blantz.airouter.TestNet.LOOPBACK;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import net.blantz.airouter.config.LogCapture;
import net.blantz.airouter.gate.NodeGates;
import net.blantz.airouter.registry.BackendEntry;
import net.blantz.airouter.registry.BackendHealthMonitor;
import net.blantz.airouter.registry.BackendRegistry;
import net.blantz.airouter.registry.BackendType;
import net.blantz.airouter.registry.ModelSwap;
import net.blantz.airouter.registry.ModelWarmupService;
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
  void setUp() throws Exception {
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
            NodeGates.ungated(),
            HttpClient.newHttpClient(),
            Clock.fixed(Instant.parse("2026-12-11T00:00:00Z"), ZoneOffset.UTC));
  }

  @AfterEach
  void tearDown() throws Exception {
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
  void unloadsOnce() throws Exception {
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
  void releases() throws Exception {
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
  void leavesAModelStillHeld() throws Exception {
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
  void heldWhileInFlight() throws Exception {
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
  void imageOnly() throws Exception {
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
  void backendsOnly() throws Exception {
    try (LogCapture log = new LogCapture(ModelSwap.class)) {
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
      // Two backends each time and nothing else: no blank model was asked for, and no blank
      // address was tried (it would be logged as a failure).
      assertEquals(4, ollama.findAll(postRequestedFor(urlEqualTo("/api/generate"))).size());
      assertTrue(
          log.lines().stream().noneMatch(l -> l.contains("couldn't unload")),
          log.lines().toString());
    }
  }

  @Test
  @DisplayName("nothing to unload: nothing happens")
  void nothing() throws Exception {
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
  void springConstructor() throws Exception {
    final ArtSwap built =
        new ArtSwap(props, server, registry, monitor, warmup, NodeGates.ungated());
    built.begin();
    assertTrue(built.holding());
    ollama.verify(3, postRequestedFor(urlEqualTo("/api/generate")).withoutHeader("Upgrade"));
  }

  @Test
  @DisplayName("at startup a server that holds its models has the hold taken up; max-hold default")
  void adopts() throws Exception {
    assertEquals(Duration.ofMinutes(15), new ArtProperties().getMaxHold());
    when(server.loaded()).thenReturn(Optional.of(false));
    swap.adopt();
    assertFalse(swap.holding());
    when(server.loaded()).thenReturn(Optional.of(true));
    swap.adopt();
    assertTrue(swap.holding());
    verify(warmup, org.mockito.Mockito.atLeastOnce())
        .leaveOut(org.mockito.ArgumentMatchers.eq(url), org.mockito.ArgumentMatchers.anyString());
    ollama.verify(0, postRequestedFor(urlEqualTo("/api/generate")));
  }
}
