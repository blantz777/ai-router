package com.lantz.airouter.registry;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.lantz.airouter.TestNet.LOOPBACK;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.lantz.airouter.config.BackendConfig;
import com.lantz.airouter.warmup.ModelWarmupService;
import java.net.http.HttpClient;
import java.time.Clock;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

@DisplayName("BackendHealthMonitor: the details")
class BackendHealthMonitorMutationTest {

  private WireMockServer one;
  private WireMockServer two;
  private String url1;
  private String url2;
  private final ModelWarmupService warmup = mock(ModelWarmupService.class);

  @BeforeEach
  void setUp() {
    one = new WireMockServer(WireMockConfiguration.options().dynamicPort().bindAddress(LOOPBACK));
    two = new WireMockServer(WireMockConfiguration.options().dynamicPort().bindAddress(LOOPBACK));
    one.start();
    two.start();
    url1 = "http://" + LOOPBACK + ":" + one.port();
    url2 = "http://" + LOOPBACK + ":" + two.port();
  }

  @AfterEach
  void tearDown() {
    one.stop();
    two.stop();
  }

  private static BackendConfig.Entry ollama(final String id, final String url, final String model) {
    final BackendConfig.Entry p = new BackendConfig.Entry();
    p.setId(id);
    p.setUrl(url);
    p.setType("ollama");
    p.setDefaultModel(model);
    return p;
  }

  private static BackendRegistry registry(final BackendConfig.Entry... entries) {
    final BackendConfig cfg = new BackendConfig();
    cfg.setBackends(List.of(entries));
    return new BackendRegistry(cfg);
  }

  private BackendHealthMonitor monitor(final BackendRegistry registry) {
    return new BackendHealthMonitor(
        registry, warmup, HttpClient.newHttpClient(), Clock.systemUTC());
  }

  private static void json(final WireMockServer server, final String path, final String... names) {
    final StringBuilder body = new StringBuilder("{\"models\":[");
    for (int i = 0; i < names.length; i++) {
      if (i > 0) body.append(',');
      body.append("{\"name\":\"").append(names[i]).append("\"}");
    }
    server.stubFor(get(urlEqualTo(path)).willReturn(okJson(body + "]}")));
  }

  @Test
  @DisplayName("a node going down is logged once, however many probes it misses")
  void downLoggedOnce() {
    json(one, "/api/tags", "m1");
    one.stubFor(get(urlEqualTo("/api/ps")).willReturn(aResponse().withStatus(500)));
    final BackendRegistry registry = registry(ollama("a", url1, "m1"));
    final BackendHealthMonitor monitor = monitor(registry);
    final Logger logger = (Logger) LoggerFactory.getLogger(BackendHealthMonitor.class);
    final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    final Level level = logger.getLevel();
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
  @DisplayName("only a recovery refreshes the index")
  void refreshOnlyOnRecovery() {
    json(one, "/api/tags", "m1");
    json(one, "/api/ps", "m1");
    final BackendRegistry registry = registry(ollama("a", url1, "m1"));
    registry.refresh();
    final BackendHealthMonitor monitor = monitor(registry);
    monitor.probe();
    one.verify(1, getRequestedFor(urlEqualTo("/api/tags")));

    one.stubFor(get(urlEqualTo("/api/ps")).willReturn(aResponse().withStatus(500)));
    monitor.probe();
    monitor.probe();
    assertFalse(registry.isHealthy("a"));
    json(one, "/api/tags", "m1", "m9");
    json(one, "/api/ps", "m1");
    monitor.probe();
    assertTrue(registry.isHealthy("a"));
    assertEquals(1, registry.resolve("m9").size(), "refreshed on recovery");
  }

  @Test
  @DisplayName("the same model on two nodes, and two models on one node, are each warmed")
  void rewarmsDistinct() {
    json(one, "/api/tags", "m1", "m2");
    json(one, "/api/ps");
    json(two, "/api/tags", "m1");
    json(two, "/api/ps");
    final BackendRegistry registry =
        registry(ollama("a", url1, "m1"), ollama("b", url2, "m1"), ollama("c", url1, "m2"));
    registry.refresh();
    monitor(registry).probe();
    verify(warmup).rewarm(argThat(e -> e.id().equals("a")));
    verify(warmup).rewarm(argThat(e -> e.id().equals("b")));
    verify(warmup).rewarm(argThat(e -> e.id().equals("c")));
  }

  @Test
  @DisplayName("no rewarm when the model is only another backend's")
  void noRewarmForAnothersModel() {
    json(one, "/api/tags", "m1", "m2");
    json(one, "/api/ps");
    final BackendConfig.Entry a = ollama("a", url1, "m1");
    a.setModels(List.of("m2"));
    final BackendRegistry registry = registry(a, ollama("b", url1, "m1"));
    registry.refresh();
    assertEquals(List.of("b"), registry.resolve("m1").stream().map(BackendEntry::id).toList());
    monitor(registry).probe();
    verifyNoInteractions(warmup);
  }

  @Test
  @DisplayName("an interrupted probe keeps the thread's interrupt")
  void interruptKept() {
    json(one, "/api/ps", "m1");
    final BackendHealthMonitor monitor = monitor(registry());
    Thread.currentThread().interrupt();
    try {
      assertTrue(monitor.loadedModels(url1).isEmpty());
      assertTrue(Thread.currentThread().isInterrupted());
    } finally {
      Thread.interrupted();
    }
  }
}
