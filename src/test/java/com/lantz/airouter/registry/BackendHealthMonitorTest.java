package com.lantz.airouter.registry;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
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
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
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

  private void ps(String... models) {
    StringBuilder body = new StringBuilder("{\"models\":[");
    for (int i = 0; i < models.length; i++) {
      if (i > 0) body.append(',');
      body.append("{\"name\":\"").append(models[i]).append("\"}");
    }
    wireMock.stubFor(get(urlEqualTo("/api/ps")).willReturn(okJson(body + "]}")));
  }

  private void tags(String... models) {
    StringBuilder body = new StringBuilder("{\"models\":[");
    for (int i = 0; i < models.length; i++) {
      if (i > 0) body.append(',');
      body.append("{\"name\":\"").append(models[i]).append("\"}");
    }
    wireMock.stubFor(get(urlEqualTo("/api/tags")).willReturn(okJson(body + "]}")));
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
  @DisplayName("a node that stops answering is marked unhealthy, and is back when it answers")
  void downAndBack() {
    tags("m1");
    ps("m1");
    BackendRegistry registry = registry(ollama("a", url, "m1"));
    registry.refresh();
    BackendHealthMonitor monitor = monitor(registry);
    wireMock.stubFor(get(urlEqualTo("/api/ps")).willReturn(aResponse().withStatus(500)));
    monitor.probe();
    assertTrue(registry.isHealthy("a"), "one missed probe isn't enough");
    monitor.probe();
    assertFalse(registry.isHealthy("a"));
    monitor.probe();
    assertNotNull(registry.healthDetails().get("a").get("lastFailureAt"));
    ps("m1");
    monitor.probe();
    assertTrue(registry.isHealthy("a"));
    assertEquals(1, registry.resolve("m1").size());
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
  @DisplayName("an unreachable, malformed or interrupted probe reads as no answer")
  void probeFailures() {
    BackendHealthMonitor monitor = monitor(registry());
    assertTrue(monitor.loadedModels("http://" + LOOPBACK + ":1").isEmpty());
    assertTrue(monitor.loadedModels("not a url").isEmpty());
    wireMock.stubFor(get(urlEqualTo("/api/ps")).willReturn(ok("not json")));
    assertTrue(monitor.loadedModels(url).isEmpty());
    Thread.currentThread().interrupt();
    try {
      assertTrue(monitor.loadedModels(url).isEmpty());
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
