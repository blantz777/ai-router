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
package net.blantz.airouter.registry;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.test.util.ReflectionTestUtils;

@DisplayName("BackendHealthMonitor")
class BackendHealthMonitorTest {

  private static final String LOOPBACK = "127.0.0.1";
  private WireMockServer wireMock;
  private String url;
  private final ModelWarmupService warmup = mock(ModelWarmupService.class);
  private final AtomicReference<Instant> now =
      new AtomicReference<>(Instant.parse("2026-11-22T00:00:00Z"));

  @BeforeEach
  void setUp() {
    wireMock =
        new WireMockServer(WireMockConfiguration.options().dynamicPort().bindAddress(LOOPBACK));
    wireMock.start();
    url = "http://" + LOOPBACK + ":" + wireMock.port();
  }

  @AfterEach
  void tearDown() {
    wireMock.stop();
  }

  private BackendConfig.Entry ollama(String id, String base, String model) {
    BackendConfig.Entry p = new BackendConfig.Entry();
    p.setId(id);
    p.setUrl(base);
    p.setType("ollama");
    p.setDefaultModel(model);
    return p;
  }

  private BackendRegistry registry(BackendConfig.Entry... entries) {
    BackendConfig cfg = new BackendConfig();
    cfg.setBackends(List.of(entries));
    return new BackendRegistry(cfg);
  }

  private BackendHealthMonitor monitor(BackendRegistry registry) {
    Clock clock =
        new Clock() {
          @Override
          public java.time.ZoneId getZone() {
            return ZoneOffset.UTC;
          }

          @Override
          public Clock withZone(java.time.ZoneId zone) {
            return this;
          }

          @Override
          public Instant instant() {
            return now.get();
          }
        };
    return new BackendHealthMonitor(registry, warmup, HttpClient.newHttpClient(), clock);
  }

  /** Ollama's list of models, as {@code /api/ps} and {@code /api/tags} both give it. */
  private static String models(String... models) {
    StringBuilder body = new StringBuilder("{\"models\":[");
    for (int i = 0; i < models.length; i++) {
      if (i > 0) body.append(',');
      body.append("{\"name\":\"").append(models[i]).append("\"}");
    }
    return body + "]}";
  }

  private void ps(String... models) {
    wireMock.stubFor(get(urlEqualTo("/api/ps")).willReturn(okJson(models(models))));
  }

  private void tags(String... models) {
    wireMock.stubFor(get(urlEqualTo("/api/tags")).willReturn(okJson(models(models))));
  }

  @Test
  @DisplayName("a node that answers stays healthy; what it has loaded is recorded")
  void loaded() {
    tags("m1", "m2");
    ps("m1", "m2");
    BackendRegistry registry = registry(ollama("a", url, "m1"), ollama("b", url, "m2"));
    registry.refresh();
    monitor(registry).probe();
    Map<String, Map<String, Object>> d = registry.healthDetails();
    assertAll(
        () -> assertEquals(true, d.get("a").get("healthy")),
        () -> assertEquals(List.of("m1", "m2"), d.get("a").get("loaded")),
        () -> assertEquals(true, d.get("b").get("modelLoaded")),
        () -> assertNull(d.get("a").get("lastFailureAt")));
    // One /api/ps per node, however many backends it has.
    wireMock.verify(1, getRequestedFor(urlEqualTo("/api/ps")));
    verifyNoInteractions(warmup);
  }

  @Test
  @DisplayName(
      "a node that stops answering is marked unhealthy; when it answers it is back, with its"
          + " models read again")
  void downAndBack() {
    tags("m1");
    ps("m1");
    BackendRegistry registry = registry(ollama("a", url, "m1"));
    registry.refresh();
    BackendHealthMonitor monitor = monitor(registry);
    // A probe of a healthy node leaves the model index alone.
    monitor.probe();
    wireMock.verify(1, getRequestedFor(urlEqualTo("/api/tags")));
    wireMock.stubFor(get(urlEqualTo("/api/ps")).willReturn(aResponse().withStatus(500)));
    monitor.probe();
    assertTrue(registry.isHealthy("a"), "one missed probe isn't enough");
    monitor.probe();
    assertFalse(registry.isHealthy("a"));
    monitor.probe();
    assertNotNull(registry.healthDetails().get("a").get("lastFailureAt"));
    tags("m1", "m9");
    ps("m1");
    monitor.probe();
    assertTrue(registry.isHealthy("a"));
    assertEquals(1, registry.resolve("m1").size());
    assertEquals(1, registry.resolve("m9").size(), "a model that arrived meanwhile is known");
  }

  @Test
  @DisplayName("a node that has never answered shows its failure and no loaded models")
  void aNodeThatNeverAnsweredHasNoLoadedModelsInItsDetails() {
    tags("m1");
    wireMock.stubFor(get(urlEqualTo("/api/ps")).willReturn(aResponse().withStatus(500)));
    BackendRegistry registry = registry(ollama("a", url, "m1"));
    registry.refresh();
    BackendHealthMonitor monitor = monitor(registry);
    monitor.probe();
    monitor.probe();
    monitor.probe();
    final Map<String, Object> details = registry.healthDetails().get("a");
    assertEquals(false, details.get("healthy"));
    assertNotNull(details.get("lastFailureAt"));
    assertNull(details.get("loaded"));
    assertNull(details.get("modelLoaded"));
    assertNull(details.get("probedAt"));
  }

  @Test
  @DisplayName("a node going down is logged once, however many probes it misses")
  void goingDownIsLoggedOnce() {
    tags("m1");
    wireMock.stubFor(get(urlEqualTo("/api/ps")).willReturn(aResponse().withStatus(500)));
    BackendRegistry registry = registry(ollama("a", url, "m1"));
    BackendHealthMonitor monitor = monitor(registry);
    Logger logger = (Logger) LoggerFactory.getLogger(BackendHealthMonitor.class);
    ListAppender<ILoggingEvent> logs = new ListAppender<>();
    Level level = logger.getLevel();
    logger.setLevel(Level.INFO);
    logs.start();
    logger.addAppender(logs);
    try {
      monitor.probe();
      monitor.probe();
      monitor.probe();
      monitor.probe();
    } finally {
      logger.detachAppender(logs);
      logger.setLevel(level);
    }
    assertFalse(registry.isHealthy("a"));
    assertEquals(
        1,
        logs.list.stream()
            .filter(e -> e.getFormattedMessage().contains("marked unhealthy"))
            .count(),
        logs.list.toString());
  }

  @Test
  @DisplayName("a model the node no longer has loaded is warmed again, at most once per interval")
  void rewarms() {
    tags("m1", "m2");
    ps("m2");
    BackendRegistry registry =
        registry(ollama("a", url, "m1"), ollama("a2", url, "m1"), ollama("b", url, "m2"));
    registry.refresh();
    BackendHealthMonitor monitor = monitor(registry);
    monitor.probe();
    monitor.probe();
    verify(warmup, times(1)).rewarm(argThat(e -> e.id().equals("a")));
    now.set(now.get().plus(Duration.ofMinutes(11)));
    monitor.probe();
    verify(warmup, times(2)).rewarm(argThat(e -> e.id().equals("a")));
    verify(warmup, never()).rewarm(argThat(e -> !e.id().equals("a")));
  }

  @Test
  @DisplayName("the same model on two nodes, and two models on one node, are each warmed")
  void rewarmsEachNodeAndModel() {
    WireMockServer other =
        new WireMockServer(WireMockConfiguration.options().dynamicPort().bindAddress(LOOPBACK));
    other.start();
    try {
      tags("m1", "m2");
      ps();
      other.stubFor(get(urlEqualTo("/api/tags")).willReturn(okJson(models("m1"))));
      other.stubFor(get(urlEqualTo("/api/ps")).willReturn(okJson(models())));
      String otherUrl = "http://" + LOOPBACK + ":" + other.port();
      BackendRegistry registry =
          registry(ollama("a", url, "m1"), ollama("b", otherUrl, "m1"), ollama("c", url, "m2"));
      registry.refresh();
      monitor(registry).probe();
      verify(warmup).rewarm(argThat(e -> e.id().equals("a")));
      verify(warmup).rewarm(argThat(e -> e.id().equals("b")));
      verify(warmup).rewarm(argThat(e -> e.id().equals("c")));
    } finally {
      other.stop();
    }
  }

  @Test
  @DisplayName("a held model is left unloaded until it is resumed")
  void holdsAModel() {
    tags("m1", "m2");
    ps("m2");
    BackendRegistry registry = registry(ollama("a", url, "m1"), ollama("b", url, "m2"));
    registry.refresh();
    BackendHealthMonitor monitor = monitor(registry);
    monitor.hold(url, "m1");
    monitor.hold(url + "/other", "m1");
    monitor.hold(url, "m2");
    monitor.probe();
    verify(warmup, never()).rewarm(any());
    assertTrue(monitor.held(url, "m1"));
    monitor.resume(url, "m1");
    assertFalse(monitor.held(url, "m1"));
    monitor.probe();
    verify(warmup, times(1)).rewarm(argThat(e -> e.id().equals("a")));
  }

  @Test
  @DisplayName("a model held twice stays out until both holds are ended")
  void holdsAreCounted() {
    tags("m1");
    ps();
    BackendRegistry registry = registry(ollama("a", url, "m1"));
    registry.refresh();
    BackendHealthMonitor monitor = monitor(registry);
    monitor.hold(url, "m1");
    monitor.hold(url, "m1");
    monitor.resume(url, "m1");
    assertTrue(monitor.held(url, "m1"));
    monitor.probe();
    verify(warmup, never()).rewarm(any());
    monitor.resume(url, "m1");
    monitor.resume(url, "m1");
    assertFalse(monitor.held(url, "m1"));
    monitor.hold(url, "m1");
    assertTrue(monitor.held(url, "m1"));
    monitor.resume(url, "m1");
    monitor.probe();
    verify(warmup, times(1)).rewarm(argThat(e -> e.id().equals("a")));
  }

  @Test
  @DisplayName("a hold is for one model on one node: the others are still warmed")
  void holdIsPerModel() {
    tags("m1", "m2");
    ps();
    BackendRegistry registry = registry(ollama("a", url, "m1"), ollama("b", url, "m2"));
    registry.refresh();
    BackendHealthMonitor monitor = monitor(registry);
    monitor.hold(url, "m2");
    monitor.hold(url + "/other", "m1");
    monitor.probe();
    verify(warmup, times(1)).rewarm(argThat(e -> e.id().equals("a")));
    verify(warmup, never()).rewarm(argThat(e -> e.id().equals("b")));
  }

  @Test
  @DisplayName(
      "no rewarm for a model the node doesn't have, a backend without a model, or when off")
  void noRewarm() {
    tags("m2");
    ps();
    BackendRegistry registry = registry(ollama("a", url, "m1"), ollama("c", url, ""));
    registry.refresh();
    BackendHealthMonitor monitor = monitor(registry);
    monitor.probe();
    verifyNoInteractions(warmup);
    tags("m1");
    registry.refresh();
    ReflectionTestUtils.setField(monitor, "rewarm", false);
    monitor.probe();
    verifyNoInteractions(warmup);
    ReflectionTestUtils.setField(monitor, "enabled", false);
    monitor.probe();
    wireMock.verify(2, getRequestedFor(urlEqualTo("/api/ps")));
  }

  @Test
  @DisplayName("no rewarm when the node's model is only another backend's to serve")
  void noRewarmForAnotherBackendsModel() {
    tags("m1", "m2");
    ps();
    // Backend a names m1 as its model but is limited to m2, so m1 on this node is b's.
    BackendConfig.Entry a = ollama("a", url, "m1");
    a.setModels(List.of("m2"));
    BackendRegistry registry = registry(a, ollama("b", url, "m1"));
    registry.refresh();
    assertEquals(List.of("b"), registry.resolve("m1").stream().map(BackendEntry::id).toList());
    monitor(registry).probe();
    verifyNoInteractions(warmup);
  }

  @Test
  @DisplayName("an unreachable, malformed or interrupted probe reads as no answer")
  void probeFailures() {
    BackendHealthMonitor monitor = monitor(registry());
    assertTrue(monitor.loadedModels("http://" + LOOPBACK + ":1").isEmpty());
    assertTrue(monitor.loadedModels("not a url").isEmpty());
    wireMock.stubFor(get(urlEqualTo("/api/ps")).willReturn(ok("not json")));
    assertTrue(monitor.loadedModels(url).isEmpty());
    // Interrupted, even a node that would answer reads as none, and the interrupt stays set
    // for whoever runs the probes.
    ps("m1");
    Thread.currentThread().interrupt();
    try {
      assertTrue(monitor.loadedModels(url).isEmpty());
      assertTrue(Thread.currentThread().isInterrupted());
    } finally {
      Thread.interrupted();
    }
    assertNotNull(new BackendHealthMonitor(registry(), warmup));
  }

  @Test
  @DisplayName("each /api/ps answer, or its absence, reaches the Ollama metrics")
  void feedsMetrics() {
    final OllamaPsMetrics metrics = mock(OllamaPsMetrics.class);
    final BackendHealthMonitor monitor = monitor(registry());
    monitor.setPsMetrics(metrics);
    ps("m1");
    assertTrue(monitor.loadedModels(url).isPresent());
    verify(metrics).seen(eq(url), any());
    wireMock.stubFor(get(urlEqualTo("/api/ps")).willReturn(serverError()));
    assertTrue(monitor.loadedModels(url).isEmpty());
    wireMock.stubFor(get(urlEqualTo("/api/ps")).willReturn(ok("not json")));
    assertTrue(monitor.loadedModels(url).isEmpty());
    Thread.currentThread().interrupt();
    try {
      assertTrue(monitor.loadedModels(url).isEmpty());
    } finally {
      Thread.interrupted();
    }
    verify(metrics, times(3)).missed(url);
  }
}
