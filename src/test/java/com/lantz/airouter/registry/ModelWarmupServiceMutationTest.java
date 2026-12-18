package com.lantz.airouter.registry;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static com.lantz.airouter.TestNet.LOOPBACK;
import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.github.tomakehurst.wiremock.http.Fault;
import com.github.tomakehurst.wiremock.stubbing.Scenario;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.slf4j.LoggerFactory;
import org.springframework.test.util.ReflectionTestUtils;

/** Retries, outcomes and timings of the warmup calls, read from the requests and the log. */
@DisplayName("ModelWarmupService: retries and outcomes")
class ModelWarmupServiceMutationTest {

  private static final long DELAY_MS = 150;

  private final Logger logger = (Logger) LoggerFactory.getLogger(ModelWarmupService.class);
  private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
  private Level level;
  private WireMockServer wireMock;
  private String baseUrl;

  @BeforeEach
  void setUp() {
    wireMock =
        new WireMockServer(WireMockConfiguration.options().dynamicPort().bindAddress(LOOPBACK));
    wireMock.start();
    baseUrl = "http://" + LOOPBACK + ":" + wireMock.port();
    level = logger.getLevel();
    logger.setLevel(Level.INFO);
    logs.start();
    logger.addAppender(logs);
  }

  @AfterEach
  void tearDown() {
    logger.detachAppender(logs);
    logger.setLevel(level);
    wireMock.stop();
  }

  private ModelWarmupService service(final List<BackendEntry> ollama) {
    final BackendRegistry registry = Mockito.mock(BackendRegistry.class);
    Mockito.when(registry.ollamaBackends()).thenReturn(ollama);
    final ModelWarmupService svc = new ModelWarmupService(registry);
    svc.setImageUrl(baseUrl);
    svc.setImageModel("image-model");
    svc.setRetryDelayMs(DELAY_MS);
    ReflectionTestUtils.setField(svc, "retryMaxAttempts", 3);
    return svc;
  }

  private BackendEntry backend() {
    return new BackendEntry("one", baseUrl, BackendType.OLLAMA, "fast", "", "One", "m1", "60s");
  }

  /** Waits (up to 30 s) for a log line whose message pattern contains {@code text}. */
  private ILoggingEvent awaitLog(final Predicate<ILoggingEvent> match) throws InterruptedException {
    for (int i = 0; i < 600; i++) {
      final Optional<ILoggingEvent> e = List.copyOf(logs.list).stream().filter(match).findFirst();
      if (e.isPresent()) return e.get();
      Thread.sleep(50);
    }
    throw new AssertionError("no such log line; got " + logs.list);
  }

  private static Predicate<ILoggingEvent> message(final String part, final String label) {
    return e ->
        e.getMessage().contains(part)
            && e.getArgumentArray() != null
            && label.equals(e.getArgumentArray()[0]);
  }

  private static void assertElapsed(final Object ms) {
    assertThat(ms).isInstanceOf(Long.class);
    assertThat((Long) ms).isBetween(0L, 120_000L);
  }

  private List<LoggedRequest> requests(final String path) {
    return wireMock.findAll(postRequestedFor(urlEqualTo(path)));
  }

  private static void assertSpacedByDelay(final List<LoggedRequest> requests) {
    for (int i = 1; i < requests.size(); i++) {
      final long gap =
          requests.get(i).getLoggedDate().getTime() - requests.get(i - 1).getLoggedDate().getTime();
      assertThat(gap).isGreaterThanOrEqualTo(DELAY_MS - 20);
    }
  }

  @Test
  @DisplayName("a non-200 answer is retried until a 200, then the model is ready")
  void retriesUntilOk() throws Exception {
    wireMock.stubFor(
        post(urlEqualTo("/api/chat"))
            .inScenario("boot")
            .whenScenarioStateIs(Scenario.STARTED)
            .willReturn(aResponse().withStatus(400).withBody("model is required"))
            .willSetStateTo("up"));
    wireMock.stubFor(
        post(urlEqualTo("/api/chat"))
            .inScenario("boot")
            .whenScenarioStateIs("up")
            .willReturn(aResponse().withStatus(200).withBody("{}")));

    service(List.of()).rewarm(backend());

    final ILoggingEvent ready = awaitLog(message("ready in", "One (m1)"));
    assertElapsed(ready.getArgumentArray()[1]);
    Thread.sleep(3 * DELAY_MS);
    assertThat(requests("/api/chat")).hasSize(2);
    assertSpacedByDelay(requests("/api/chat"));
  }

  @Test
  @DisplayName("a node that keeps refusing is tried max-attempts times; the last answer is logged")
  void non200ExhaustsTheAttempts() throws Exception {
    wireMock.stubFor(
        post(urlEqualTo("/api/chat"))
            .willReturn(aResponse().withStatus(500).withBody("internal error")));

    service(List.of()).rewarm(backend());

    final ILoggingEvent warn = awaitLog(message("returned HTTP", "One (m1)"));
    assertThat(warn.getLevel()).isEqualTo(Level.WARN);
    assertThat(warn.getArgumentArray()[1]).isEqualTo(500);
    assertElapsed(warn.getArgumentArray()[2]);
    assertThat(warn.getArgumentArray()[3]).isEqualTo("internal error");
    Thread.sleep(3 * DELAY_MS);
    assertThat(requests("/api/chat")).hasSize(3);
    assertSpacedByDelay(requests("/api/chat"));
    assertThat(logs.list).noneMatch(message("ready in", "One (m1)"));
    assertThat(logs.list).noneMatch(message("failed after", "One (m1)"));
  }

  @Test
  @DisplayName("a send that keeps failing is tried max-attempts times, then the failure is logged")
  void failuresExhaustTheAttempts() throws Exception {
    wireMock.stubFor(
        post(urlEqualTo("/api/chat"))
            .willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)));

    service(List.of()).rewarm(backend());

    final ILoggingEvent failed = awaitLog(message("failed after", "One (m1)"));
    assertElapsed(failed.getArgumentArray()[1]);
    Thread.sleep(3 * DELAY_MS);
    assertThat(requests("/api/chat")).hasSize(3);
    assertSpacedByDelay(requests("/api/chat"));
  }

  @Test
  @DisplayName("rewarm skips a backend without a default model")
  void rewarmSkipsBlankModel() throws Exception {
    wireMock.stubFor(
        post(urlEqualTo("/api/chat")).willReturn(aResponse().withStatus(200).withBody("{}")));
    final ModelWarmupService svc = service(List.of());
    svc.rewarm(
        new BackendEntry("none", baseUrl, BackendType.OLLAMA, "fast", "", "None", "", "60s"));
    svc.rewarm(backend());
    awaitLog(message("ready in", "One (m1)"));
    Thread.sleep(3 * DELAY_MS);
    assertThat(requests("/api/chat")).hasSize(1);
    assertThat(logs.list).noneMatch(e -> e.getFormattedMessage().contains("None ("));
  }

  @Test
  @DisplayName("warmUp loads the image model; a 200 is ready and the pool is shut down after")
  void imageModelReadyAndPoolShutDown() throws Exception {
    wireMock.stubFor(
        post(urlEqualTo("/api/generate"))
            .willReturn(aResponse().withStatus(200).withBody("{\"response\":\"ok\"}")));
    final Set<Thread> before = Thread.getAllStackTraces().keySet();

    service(List.of()).warmUp();

    final ILoggingEvent ready = awaitLog(message("ready in", "ImageModel (image-model)"));
    assertElapsed(ready.getArgumentArray()[1]);
    awaitLog(e -> e.getMessage().contains("all nodes ready"));
    wireMock.verify(
        1,
        postRequestedFor(urlEqualTo("/api/generate"))
            .withRequestBody(matchingJsonPath("$.model", equalTo("image-model")))
            .withRequestBody(matchingJsonPath("$.keep_alive", equalTo("-1"))));
    assertThat(logs.list).noneMatch(message("returned HTTP", "ImageModel (image-model)"));

    // The warmup pool's threads end once it is shut down.
    Set<Thread> pool = Set.of();
    for (int i = 0; i < 100; i++) {
      pool =
          Thread.getAllStackTraces().keySet().stream()
              .filter(t -> !before.contains(t))
              .filter(t -> t.getName().startsWith("pool-"))
              .collect(Collectors.toSet());
      if (pool.isEmpty()) break;
      Thread.sleep(50);
    }
    assertThat(pool).isEmpty();
  }

  @Test
  @DisplayName("an image model that keeps answering non-200 is logged with its status and time")
  void imageModelNon200() throws Exception {
    wireMock.stubFor(
        post(urlEqualTo("/api/generate"))
            .willReturn(aResponse().withStatus(503).withBody("service unavailable")));

    service(List.of()).warmUp();

    final ILoggingEvent warn = awaitLog(message("returned HTTP", "ImageModel (image-model)"));
    assertThat(warn.getArgumentArray()[1]).isEqualTo(503);
    assertElapsed(warn.getArgumentArray()[2]);
    assertThat(warn.getArgumentArray()[3]).isEqualTo("service unavailable");
    assertThat(logs.list).noneMatch(message("ready in", "ImageModel (image-model)"));
  }

  @Test
  @DisplayName("an unreachable image model is logged as failed with its time")
  void imageModelFails() throws Exception {
    wireMock.stubFor(
        post(urlEqualTo("/api/generate"))
            .willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)));

    service(List.of()).warmUp();

    final ILoggingEvent failed = awaitLog(message("failed after", "ImageModel (image-model)"));
    assertElapsed(failed.getArgumentArray()[1]);
  }

  @Test
  @DisplayName("a model left out is not warmed at startup; the others are")
  void leftOut() throws Exception {
    wireMock.stubFor(
        post(urlEqualTo("/api/chat")).willReturn(aResponse().withStatus(200).withBody("{}")));
    final BackendEntry other =
        new BackendEntry("two", baseUrl, BackendType.OLLAMA, "fast", "", "Two", "m2", "60s");
    final ModelWarmupService svc = service(List.of(backend(), other));
    svc.leaveOut(baseUrl, "m1");

    svc.warmUp();

    awaitLog(message("ready in", "Two (m2)"));
    awaitLog(e -> e.getMessage().contains("all nodes ready"));
    awaitLog(e -> e.getMessage().contains("leaving {} on {} unloaded"));
    assertThat(requests("/api/chat")).hasSize(1);
    assertThat(requests("/api/chat").get(0).getBodyAsString()).contains("m2");
  }
}
