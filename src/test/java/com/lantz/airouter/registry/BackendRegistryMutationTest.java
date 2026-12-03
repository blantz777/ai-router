package com.lantz.airouter.registry;

import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.lantz.airouter.TestNet.LOOPBACK;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.lantz.airouter.config.BackendConfig;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.test.util.ReflectionTestUtils;

@DisplayName("BackendRegistry: the details")
class BackendRegistryMutationTest {

  private WireMockServer wireMock;
  private String baseUrl;

  @BeforeEach
  void setUp() {
    wireMock =
        new WireMockServer(WireMockConfiguration.options().dynamicPort().bindAddress(LOOPBACK));
    wireMock.start();
    baseUrl = "http://" + LOOPBACK + ":" + wireMock.port();
  }

  @AfterEach
  void tearDown() {
    wireMock.stop();
  }

  private static BackendConfig.Entry entry(
      final String id, final String url, final String type, final String defaultModel) {
    final BackendConfig.Entry p = new BackendConfig.Entry();
    p.setId(id);
    p.setUrl(url);
    p.setType(type);
    p.setApiKey("");
    p.setDefaultModel(defaultModel);
    return p;
  }

  private static BackendRegistry registry(final BackendConfig.Entry... entries) {
    final BackendConfig cfg = new BackendConfig();
    cfg.setBackends(List.of(entries));
    return new BackendRegistry(cfg);
  }

  private void tags(final String body) {
    wireMock.stubFor(get(urlEqualTo("/api/tags")).willReturn(okJson(body)));
  }

  @Test
  @DisplayName(
      "health of an unknown, a healthy and an unhealthy backend; markHealthy says if it was down")
  void health() {
    final BackendRegistry reg = registry(entry("a", baseUrl, "ollama", "m"));
    assertFalse(reg.isHealthy("ghost"));
    assertFalse(reg.markHealthy("ghost"));
    assertTrue(reg.isHealthy("a"));
    assertFalse(reg.markHealthy("a"), "it was healthy already");
    reg.markUnhealthy("a");
    assertFalse(reg.isHealthy("a"));
    assertTrue(reg.markHealthy("a"));
    assertTrue(reg.isHealthy("a"));
  }

  @Test
  @DisplayName("markUnhealthy logs only the change")
  void markUnhealthyLogsOnce() {
    final Logger logger = (Logger) LoggerFactory.getLogger(BackendRegistry.class);
    final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    final Level level = logger.getLevel();
    logger.setLevel(Level.INFO);
    logs.start();
    logger.addAppender(logs);
    try {
      final BackendRegistry reg = registry(entry("a", baseUrl, "ollama", "m"));
      reg.markUnhealthy("a");
      reg.markUnhealthy("a");
    } finally {
      logger.detachAppender(logs);
      logger.setLevel(level);
    }
    assertEquals(
        1,
        logs.list.stream()
            .filter(e -> e.getLevel() == Level.WARN)
            .filter(e -> e.getFormattedMessage().contains("marked 'a' unhealthy"))
            .count());
  }

  @Test
  @DisplayName("two primaries keep their order, and a primary listed first stays first")
  void resolveOrderWithPrimaries() {
    tags("{\"models\":[{\"name\":\"m\"}]}");
    final BackendRegistry both =
        registry(entry("p1", baseUrl, "ollama", "m"), entry("p2", baseUrl, "ollama", "m"));
    both.refresh();
    assertEquals(List.of("p1", "p2"), both.resolve("m").stream().map(BackendEntry::id).toList());

    final BackendRegistry first =
        registry(entry("p", baseUrl, "ollama", "m"), entry("o", baseUrl, "ollama", "x"));
    first.refresh();
    assertEquals(List.of("p", "o"), first.resolve("m").stream().map(BackendEntry::id).toList());
  }

  @Test
  @DisplayName("blank OpenAI ids and Gemini names are not indexed")
  void blankNamesSkipped() {
    wireMock.stubFor(
        get(urlEqualTo("/v1/models"))
            .willReturn(okJson("{\"data\":[{\"id\":\"\"},{\"id\":\"o\"}]}")));
    wireMock.stubFor(
        get(urlPathEqualTo("/v1beta/models"))
            .willReturn(okJson("{\"models\":[{\"name\":\"models/\"},{\"name\":\"g\"}]}")));
    final BackendRegistry reg =
        registry(entry("o", baseUrl, "openai", "o"), entry("g", baseUrl, "gemini", "g"));
    reg.refresh();
    assertEquals(1, reg.resolve("o").size());
    assertEquals(1, reg.resolve("g").size());
    assertTrue(reg.resolve("").isEmpty());
    assertEquals(2, reg.allModels().size());
  }

  @Test
  @DisplayName("role lookups skip a backend with no health entry")
  void roleLookupsSkipMissingHealth() {
    final BackendConfig.Entry v = entry("v", baseUrl, "ollama", "m");
    v.setRole("vision");
    final BackendRegistry reg = registry(v);
    @SuppressWarnings("unchecked")
    final Map<String, AtomicBoolean> health =
        (Map<String, AtomicBoolean>) ReflectionTestUtils.getField(reg, "healthMap");
    health.remove("v");
    assertTrue(reg.findByRole("vision").isEmpty());
    assertTrue(reg.findAllByRole("vision").isEmpty());
  }

  @Test
  @DisplayName("interrupted while asking /api/show: the interrupt is kept")
  void showFamilyInterrupted() throws Exception {
    tags("{\"models\":[{\"name\":\"fam-interrupt:1b\"}]}");
    wireMock.stubFor(
        post(urlEqualTo("/api/show"))
            .willReturn(okJson("{\"details\":{\"family\":\"x\"}}").withFixedDelay(10_000)));
    final BackendRegistry reg = registry(entry("a", baseUrl, "ollama", "fam-interrupt:1b"));
    final AtomicBoolean interrupted = new AtomicBoolean();
    final Thread t =
        new Thread(
            () -> {
              reg.refresh();
              interrupted.set(Thread.currentThread().isInterrupted());
            });
    t.start();
    final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (wireMock.findAll(postRequestedFor(urlEqualTo("/api/show"))).isEmpty()) {
      if (System.nanoTime() > deadline) throw new AssertionError("no /api/show request");
      Thread.sleep(5);
    }
    t.interrupt();
    t.join(5000);
    assertFalse(t.isAlive());
    assertTrue(interrupted.get());
    assertEquals(1, reg.resolve("fam-interrupt:1b").size());
  }
}
