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
package net.blantz.airouter.music;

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
import java.util.concurrent.atomic.AtomicReference;
import net.blantz.airouter.gate.NodeGates;
import net.blantz.airouter.registry.BackendEntry;
import net.blantz.airouter.registry.BackendHealthMonitor;
import net.blantz.airouter.registry.BackendRegistry;
import net.blantz.airouter.registry.BackendType;
import net.blantz.airouter.registry.ModelWarmupService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("MusicSwap")
class MusicSwapTest {

  private final MusicProperties props = new MusicProperties();
  private final MusicServer server = mock(MusicServer.class);
  private final BackendRegistry registry = mock(BackendRegistry.class);
  private final BackendHealthMonitor monitor = mock(BackendHealthMonitor.class);
  private final ModelWarmupService warmup = mock(ModelWarmupService.class);
  private final AtomicReference<Instant> now =
      new AtomicReference<>(Instant.parse("2026-12-04T00:00:00Z"));
  private WireMockServer ollama;
  private String url;
  private BackendEntry code;
  private MusicSwap swap;

  @BeforeEach
  void setUp() throws Exception {
    ollama =
        new WireMockServer(WireMockConfiguration.options().dynamicPort().bindAddress(LOOPBACK));
    ollama.start();
    url = "http://" + LOOPBACK + ":" + ollama.port();
    ollama.stubFor(post("/api/generate").willReturn(okJson("{\"done\":true}")));
    code = backend("ultra-code", "coder");
    when(registry.allBackends())
        .thenReturn(List.of(backend("ultra-plan", "planner"), backend("empty", ""), code));
    props.setSwapBackend("ultra-code");
    props.setReleaseAfter(Duration.ofMinutes(10));
    final Clock clock =
        new Clock() {
          @Override
          public java.time.ZoneId getZone() {
            return ZoneOffset.UTC;
          }

          @Override
          public Clock withZone(final java.time.ZoneId zone) {
            return this;
          }

          @Override
          public Instant instant() {
            return now.get();
          }
        };
    swap =
        new MusicSwap(
            props,
            server,
            registry,
            monitor,
            warmup,
            NodeGates.ungated(),
            HttpClient.newHttpClient(),
            clock);
  }

  @AfterEach
  void tearDown() throws Exception {
    ollama.stop();
  }

  private BackendEntry backend(final String id, final String model) {
    return new BackendEntry(id, url, BackendType.OLLAMA, "role", "", id, model, "60s");
  }

  @Test
  @DisplayName("the first song unloads the swap model and holds it; later ones don't again")
  void unloadsOnce() throws Exception {
    assertFalse(swap.holding());

    swap.begin();
    swap.begin();

    assertTrue(swap.holding());
    verify(monitor, times(1)).hold(url, "coder");
    ollama.verify(
        1,
        postRequestedFor(urlEqualTo("/api/generate"))
            .withRequestBody(matchingJsonPath("$.model", equalTo("coder")))
            .withRequestBody(matchingJsonPath("$.keep_alive", equalTo("0"))));
  }

  @Test
  @DisplayName("the model comes back once no song is in flight and the music server is unloaded")
  void releases() throws Exception {
    when(server.loaded()).thenReturn(Optional.of(true));
    swap.begin();
    swap.begin();
    swap.end();
    swap.release();
    verify(server, never()).loaded();
    swap.end();
    swap.release();
    assertTrue(swap.holding());
    verify(warmup, never()).rewarm(any());

    when(server.loaded()).thenReturn(Optional.of(false));
    swap.release();

    assertFalse(swap.holding());
    verify(monitor).resume(url, "coder");
    verify(warmup).rewarm(code);
    swap.release();
    verify(warmup, times(1)).rewarm(any());
  }

  @Test
  @DisplayName("a music server that doesn't answer counts as unloaded")
  void releasesWhenTheServerIsDown() throws Exception {
    when(server.loaded()).thenReturn(Optional.empty());
    swap.begin();
    swap.end();
    swap.release();
    assertFalse(swap.holding());
    verify(warmup).rewarm(code);
  }

  @Test
  @DisplayName("the model comes back after release-after even if the music server stays loaded")
  void releasesWhenOverdue() throws Exception {
    when(server.loaded()).thenReturn(Optional.of(true));
    swap.begin();
    swap.end();
    now.set(now.get().plus(Duration.ofMinutes(10)).minusSeconds(1));
    swap.release();
    assertTrue(swap.holding());
    now.set(now.get().plusSeconds(1));
    swap.release();
    assertFalse(swap.holding());
    verify(warmup).rewarm(code);
  }

  @Test
  @DisplayName("a song after a release unloads the model again")
  void unloadsAgain() throws Exception {
    when(server.loaded()).thenReturn(Optional.of(false));
    swap.begin();
    swap.end();
    swap.release();
    swap.begin();
    assertTrue(swap.holding());
    ollama.verify(2, postRequestedFor(urlEqualTo("/api/generate")));
  }

  @Test
  @DisplayName("nothing is unloaded without a swap backend, or with one that isn't configured")
  void noSwapBackend() throws Exception {
    // A backend whose id is blank, though a real one never is, still isn't what a blank setting
    // names.
    when(registry.allBackends())
        .thenReturn(List.of(backend(" ", "ghost"), backend("empty", ""), code));
    props.setSwapBackend(" ");
    swap.begin();
    props.setSwapBackend("nobody");
    swap.begin();
    props.setSwapBackend("empty");
    swap.begin();
    swap.end();
    swap.release();

    assertFalse(swap.holding());
    verifyNoInteractions(monitor, warmup, server);
    ollama.verify(0, postRequestedFor(urlEqualTo("/api/generate")));
  }

  @Test
  @DisplayName("an Ollama that refuses or is down still leaves the model held")
  void unloadFails() throws Exception {
    ollama.stubFor(post("/api/generate").willReturn(aResponse().withStatus(500)));
    swap.begin();
    assertTrue(swap.holding());
    when(server.loaded()).thenReturn(Optional.of(false));
    swap.end();
    swap.release();
    ollama.stop();
    swap.begin();
    assertTrue(swap.holding());
    verify(monitor, times(2)).hold(url, "coder");
  }

  @Test
  @DisplayName("an interrupted unload keeps the interrupt")
  void unloadInterrupted() throws Exception {
    Thread.currentThread().interrupt();
    swap.begin();
    assertTrue(Thread.interrupted());
    assertTrue(swap.holding());
  }

  @Test
  @DisplayName("the Spring constructor builds a working swap")
  void springConstructor() throws Exception {
    final MusicSwap built =
        new MusicSwap(props, server, registry, monitor, warmup, NodeGates.ungated());
    built.begin();
    assertTrue(built.holding());
    ollama.verify(postRequestedFor(urlEqualTo("/api/generate")).withoutHeader("Upgrade"));
  }

  @Test
  @DisplayName("at startup a server that holds its models has the hold taken up; max-hold default")
  void adopts() throws Exception {
    assertEquals(Duration.ofMinutes(15), new MusicProperties().getMaxHold());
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

  @Test
  @DisplayName("a request waits for the model after a song: the server is asked for its memory")
  void asksTheServerToLetGo() throws Exception {
    final NodeGates gates = mock(NodeGates.class);
    when(gates.reserve(url, "coder", net.blantz.airouter.gate.Priority.BACKGROUND))
        .thenReturn(mock(net.blantz.airouter.gate.NodeGate.Permit.class));
    final MusicSwap gated =
        new MusicSwap(
            props,
            server,
            registry,
            monitor,
            warmup,
            gates,
            HttpClient.newHttpClient(),
            Clock.systemUTC());
    when(server.loaded()).thenReturn(Optional.of(true));
    gated.begin();
    gated.end();
    gated.release();
    verify(server, never()).unload();

    when(gates.queued(url, "coder")).thenReturn(1);
    gated.release();
    verify(server).unload();
    assertTrue(gated.holding(), "until the server says its models are gone");
  }
}
