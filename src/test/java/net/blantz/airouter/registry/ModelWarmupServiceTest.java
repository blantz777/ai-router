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
import static net.blantz.airouter.TestNet.LOOPBACK;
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
import org.slf4j.LoggerFactory;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * The warmup runs in the background and its callers don't wait, so each test waits for the log line
 * that ends the work it looks at, then reads the requests Ollama got and what was logged.
 */
@DisplayName("ModelWarmupService")
class ModelWarmupServiceTest {

  /** Between attempts; long enough to tell a pause from none. */
  private static final long DELAY_MS = 150;

  private static final String IMAGE = "ImageModel (image-model)";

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

  private static BackendConfig.Entry backend(
      final String id, final String url, final String label, final String model, final int numCtx) {
    final BackendConfig.Entry entry = new BackendConfig.Entry();
    entry.setId(id);
    entry.setUrl(url);
    entry.setLabel(label);
    entry.setDefaultModel(model);
    entry.setNumCtx(numCtx);
    return entry;
  }

  private BackendConfig.Entry backend(final String id, final String label, final String model) {
    return backend(id, baseUrl, label, model, 0);
  }

  /** A service over a registry of these backends, its image model on the same stand-in node. */
  private ModelWarmupService service(final BackendConfig.Entry... backends) {
    return service(baseUrl, backends);
  }

  private ModelWarmupService service(final String imageUrl, final BackendConfig.Entry... backends) {
    final BackendConfig config = new BackendConfig();
    config.setBackends(List.of(backends));
    final ModelWarmupService svc = new ModelWarmupService(new BackendRegistry(config));
    svc.setImageUrl(imageUrl);
    svc.setImageModel("image-model");
    svc.setRetryDelayMs(DELAY_MS);
    ReflectionTestUtils.setField(svc, "retryMaxAttempts", 3);
    return svc;
  }

  private BackendConfig.Entry[] fiveNodes() {
    return new BackendConfig.Entry[] {
      backend("fast", "Fast", "fast-model"),
      backend("macpro", "Mac Pro", "macpro-model"),
      backend("mini1", "Mini 1", "mini1-model"),
      backend("mini2", "Mini 2", "mini2-model"),
      backend("mini3", "Mini 3", "mini3-model")
    };
  }

  private static final List<String> FIVE_LABELS =
      List.of(
          "Fast (fast-model)",
          "Mac Pro (macpro-model)",
          "Mini 1 (mini1-model)",
          "Mini 2 (mini2-model)",
          "Mini 3 (mini3-model)");

  private BackendEntry one() {
    return new BackendEntry("one", baseUrl, BackendType.OLLAMA, "fast", "", "One", "m1", "60s");
  }

  private void chatAnswers(final int status, final String body) {
    wireMock.stubFor(
        post(urlEqualTo("/api/chat")).willReturn(aResponse().withStatus(status).withBody(body)));
  }

  private void generateAnswers(final int status, final String body) {
    wireMock.stubFor(
        post(urlEqualTo("/api/generate"))
            .willReturn(aResponse().withStatus(status).withBody(body)));
  }

  /** Waits (up to 30 s) for a log line that matches. */
  private ILoggingEvent awaitLog(final Predicate<ILoggingEvent> match) throws InterruptedException {
    for (int i = 0; i < 600; i++) {
      final Optional<ILoggingEvent> e = List.copyOf(logs.list).stream().filter(match).findFirst();
      if (e.isPresent()) return e.get();
      Thread.sleep(50);
    }
    throw new AssertionError("no such log line; got " + logs.list);
  }

  /** Waits for the startup warmup to end: every model and the embedding model done. */
  private void awaitWarmUpDone() throws InterruptedException {
    awaitLog(e -> e.getMessage().contains("all nodes ready"));
  }

  /**
   * Gives a request that should not be sent the time to arrive, before a test says it wasn't. No
   * test passes because of this pause; without it one could only pass too easily.
   */
  private static void graceForStrayRequests() throws InterruptedException {
    Thread.sleep(3 * DELAY_MS);
  }

  /** A log line about {@code label} whose message has {@code part}. */
  private static Predicate<ILoggingEvent> message(final String part, final String label) {
    return e ->
        e.getMessage().contains(part)
            && e.getArgumentArray() != null
            && label.equals(e.getArgumentArray()[0]);
  }

  /** A logged duration is a plausible one: not negative, not a clock reading. */
  private static void assertElapsed(final Object ms) {
    assertThat(ms).isInstanceOf(Long.class);
    assertThat((Long) ms).isBetween(0L, 120_000L);
  }

  private List<LoggedRequest> requests(final String path) {
    return wireMock.findAll(postRequestedFor(urlEqualTo(path)));
  }

  /** Each attempt came at least the retry delay after the one before (a pause is never short). */
  private static void assertSpacedByDelay(final List<LoggedRequest> requests) {
    for (int i = 1; i < requests.size(); i++) {
      final long gap =
          requests.get(i).getLoggedDate().getTime() - requests.get(i - 1).getLoggedDate().getTime();
      assertThat(gap).isGreaterThanOrEqualTo(DELAY_MS - 20);
    }
  }

  // ── The startup warmup ──────────────────────────────────────────────────

  @Test
  @DisplayName("warmUp loads every node's model and the image model, then ends its thread pool")
  void warmUpLoadsEveryModel() throws Exception {
    chatAnswers(200, "{\"message\":{\"content\":\"hi\"}}");
    generateAnswers(200, "{\"response\":\"ok\"}");
    final Set<Thread> before = Thread.getAllStackTraces().keySet();

    service(fiveNodes()).warmUp();

    final ILoggingEvent ready = awaitLog(message("ready in", IMAGE));
    assertElapsed(ready.getArgumentArray()[1]);
    final ILoggingEvent done = awaitLog(e -> e.getMessage().contains("all nodes ready"));
    assertElapsed(done.getArgumentArray()[0]);
    for (final String label : FIVE_LABELS) {
      assertThat(logs.list).anyMatch(message("ready in", label));
    }
    assertThat(requests("/api/chat")).hasSize(5);
    wireMock.verify(
        1,
        postRequestedFor(urlEqualTo("/api/generate"))
            .withRequestBody(matchingJsonPath("$.model", equalTo("image-model")))
            .withRequestBody(matchingJsonPath("$.keep_alive", equalTo("-1"))));
    assertThat(logs.list).noneMatch(message("returned HTTP", IMAGE));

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
  @DisplayName("warmUp ends even when every chat node refuses; each refusal is logged")
  void warmUpChatNon200() throws Exception {
    chatAnswers(500, "internal error");
    generateAnswers(200, "{\"response\":\"ok\"}");

    service(fiveNodes()).warmUp();

    awaitWarmUpDone();
    for (final String label : FIVE_LABELS) {
      assertThat(logs.list).anyMatch(message("returned HTTP", label));
      assertThat(logs.list).noneMatch(message("ready in", label));
    }
    assertThat(logs.list).anyMatch(message("ready in", IMAGE));
  }

  @Test
  @DisplayName("an image model that keeps answering non-200 is logged with its status and time")
  void warmUpImageNon200() throws Exception {
    chatAnswers(200, "{\"message\":{\"content\":\"hi\"}}");
    generateAnswers(503, "service unavailable");

    service(fiveNodes()).warmUp();

    final ILoggingEvent warn = awaitLog(message("returned HTTP", IMAGE));
    assertThat(warn.getArgumentArray()[1]).isEqualTo(503);
    assertElapsed(warn.getArgumentArray()[2]);
    assertThat(warn.getArgumentArray()[3]).isEqualTo("service unavailable");
    awaitWarmUpDone();
    assertThat(logs.list).noneMatch(message("ready in", IMAGE));
    assertThat(requests("/api/chat")).hasSize(5);
  }

  @Test
  @DisplayName("warmUp skips backends that have a blank default-model")
  void warmUpSkipsBlankDefaultModel() throws Exception {
    chatAnswers(200, "{}");
    generateAnswers(200, "{}");

    service(backend("nomodel", "No Model", "")).warmUp();

    awaitWarmUpDone();
    wireMock.verify(0, postRequestedFor(urlEqualTo("/api/chat")));
  }

  @Test
  @DisplayName("warmUp sends only one /api/chat request per unique url+model pair (dedup)")
  void warmUpDeduplicatesSameUrlAndModel() throws Exception {
    chatAnswers(200, "{\"message\":{\"content\":\"hi\"}}");
    generateAnswers(200, "{\"response\":\"ok\"}");

    service(backend("node1", "Node 1", "shared-model"), backend("node2", "Node 2", "shared-model"))
        .warmUp();

    awaitWarmUpDone();
    wireMock.verify(1, postRequestedFor(urlEqualTo("/api/chat")));
  }

  @Test
  @DisplayName("a model left out is not warmed at startup; the others are")
  void aModelLeftOutIsNotWarmed() throws Exception {
    chatAnswers(200, "{}");
    final ModelWarmupService svc =
        service(backend("one", "One", "m1"), backend("two", "Two", "m2"));
    svc.leaveOut(baseUrl, "m1");

    svc.warmUp();

    awaitLog(message("ready in", "Two (m2)"));
    awaitWarmUpDone();
    awaitLog(e -> e.getMessage().contains("leaving {} on {} unloaded"));
    assertThat(requests("/api/chat")).hasSize(1);
    assertThat(requests("/api/chat").get(0).getBodyAsString()).contains("m2");
  }

  @Test
  @DisplayName("unreachable nodes are logged as failed, with the time it took; warmUp still ends")
  void warmUpConnectionRefused() throws Exception {
    final String deadUrl = "http://localhost:1";

    service(deadUrl, backend("dead", deadUrl, "Dead", "dead-model", 0)).warmUp();

    final ILoggingEvent failed = awaitLog(message("failed after", IMAGE));
    assertElapsed(failed.getArgumentArray()[1]);
    awaitLog(message("failed after", "Dead (dead-model)"));
    awaitWarmUpDone();
  }

  @Test
  @DisplayName("warmUp sends options.num_ctx only for backends that set one")
  void warmUpSendsNumCtxWhenSet() throws Exception {
    chatAnswers(200, "{\"message\":{\"content\":\"hi\"}}");
    generateAnswers(200, "{\"response\":\"ok\"}");

    service(
            backend("ctx", baseUrl, "Ctx", "ctx-model", 16384),
            backend("noctx", "NoCtx", "plain-model"))
        .warmUp();

    awaitWarmUpDone();
    wireMock.verify(
        1,
        postRequestedFor(urlEqualTo("/api/chat"))
            .withRequestBody(matchingJsonPath("$.model", equalTo("ctx-model")))
            .withRequestBody(matchingJsonPath("$.options.num_ctx", equalTo("16384"))));
    wireMock.verify(
        1,
        postRequestedFor(urlEqualTo("/api/chat"))
            .withRequestBody(matchingJsonPath("$.model", equalTo("plain-model")))
            .withRequestBody(notMatching(".*num_ctx.*")));
  }

  // ── One model again, and the retries every warmup call makes ────────────────

  @Test
  @DisplayName("rewarm loads one backend's model again; a backend without a model is skipped")
  void rewarm() throws Exception {
    chatAnswers(200, "{}");
    final ModelWarmupService svc = service();
    svc.rewarm(
        new BackendEntry("none", baseUrl, BackendType.OLLAMA, "fast", "", "None", "", "60s"));
    svc.rewarm(
        new BackendEntry("one", baseUrl, BackendType.OLLAMA, "fast", "", "One", "m1", "60s", 4096));

    awaitLog(message("ready in", "One (m1)"));
    graceForStrayRequests();
    assertThat(requests("/api/chat")).hasSize(1);
    wireMock.verify(
        1,
        postRequestedFor(urlEqualTo("/api/chat"))
            .withRequestBody(containing("\"model\":\"m1\""))
            .withRequestBody(containing("\"num_ctx\":4096")));
    assertThat(logs.list).noneMatch(e -> e.getFormattedMessage().contains("None ("));
  }

  @Test
  @DisplayName("a non-200 answer is retried until a 200, then the model is ready")
  void aRefusalIsRetriedUntilTheNodeAnswers() throws Exception {
    // What a reboot looks like: Ollama refuses the first call, moments before it is up.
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

    service().rewarm(one());

    final ILoggingEvent ready = awaitLog(message("ready in", "One (m1)"));
    assertElapsed(ready.getArgumentArray()[1]);
    graceForStrayRequests();
    assertThat(requests("/api/chat")).hasSize(2);
    assertSpacedByDelay(requests("/api/chat"));
  }

  @Test
  @DisplayName("a node that keeps refusing is tried max-attempts times; the last answer is logged")
  void aNodeThatKeepsRefusingIsTriedMaxAttemptsTimes() throws Exception {
    chatAnswers(500, "internal error");

    service().rewarm(one());

    final ILoggingEvent warn = awaitLog(message("returned HTTP", "One (m1)"));
    assertThat(warn.getLevel()).isEqualTo(Level.WARN);
    assertThat(warn.getArgumentArray()[1]).isEqualTo(500);
    assertElapsed(warn.getArgumentArray()[2]);
    assertThat(warn.getArgumentArray()[3]).isEqualTo("internal error");
    graceForStrayRequests();
    assertThat(requests("/api/chat")).hasSize(3);
    assertSpacedByDelay(requests("/api/chat"));
    assertThat(logs.list).noneMatch(message("ready in", "One (m1)"));
    assertThat(logs.list).noneMatch(message("failed after", "One (m1)"));
  }

  @Test
  @DisplayName("a send that keeps failing is tried max-attempts times, then the failure is logged")
  void aSendThatKeepsFailingIsTriedMaxAttemptsTimes() throws Exception {
    wireMock.stubFor(
        post(urlEqualTo("/api/chat"))
            .willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)));

    service().rewarm(one());

    final ILoggingEvent failed = awaitLog(message("failed after", "One (m1)"));
    assertElapsed(failed.getArgumentArray()[1]);
    graceForStrayRequests();
    assertThat(requests("/api/chat")).hasSize(3);
    assertSpacedByDelay(requests("/api/chat"));
  }
}
