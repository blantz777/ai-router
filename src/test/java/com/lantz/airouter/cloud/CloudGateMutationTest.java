package com.lantz.airouter.cloud;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lantz.airouter.feedback.RequestTrace;
import com.lantz.airouter.metrics.Spans;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.tracing.test.simple.SimpleSpan;
import io.micrometer.tracing.test.simple.SimpleTracer;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

@DisplayName("CloudGate: the details")
class CloudGateMutationTest {

  private static final String CLOUD = "https://8.8.8.8/v1/messages";

  @TempDir Path dir;

  private final ObjectMapper mapper = new ObjectMapper();
  private final CloudGateTest.MutableClock clock =
      new CloudGateTest.MutableClock(Instant.parse("2026-11-10T12:00:00Z"));
  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
  private final Logger logger = (Logger) LoggerFactory.getLogger(CloudGate.class);
  private Level level;
  private CloudProperties props;

  @BeforeEach
  void setUp() {
    props = new CloudProperties();
    props.setLogFile(dir.resolve("logs/cloud.jsonl").toString());
    props.getPrices().put("claude-sonnet-5-5", "2,10");
    props.getPrices().put("claude-sonnet", "3,15");
    Metrics.globalRegistry.clear();
    Metrics.addRegistry(registry);
    level = logger.getLevel();
    logger.setLevel(Level.DEBUG);
    logs.start();
    logger.addAppender(logs);
  }

  @AfterEach
  void tearDown() {
    logger.detachAppender(logs);
    logger.setLevel(level);
    Metrics.removeRegistry(registry);
    Spans.use(null);
  }

  private CloudGate gate() {
    return new CloudGate(props, mapper, clock);
  }

  private List<String> messages(final Level at) {
    return logs.list.stream()
        .filter(e -> e.getLevel() == at)
        .map(ILoggingEvent::getFormattedMessage)
        .toList();
  }

  private double count(final String outcome) {
    final var c = registry.find("router.cloud.calls").tag("outcome", outcome).counter();
    return c == null ? 0 : c.count();
  }

  @Test
  @DisplayName("the startup line says whether cloud calls are on")
  void startupLine() {
    gate();
    assertTrue(messages(Level.INFO).get(0).contains("cloud calls OFF"), logs.list.toString());
    logs.list.clear();
    props.setEnabled(true);
    gate();
    assertTrue(messages(Level.INFO).get(0).contains("cloud calls ON"), logs.list.toString());
    assertTrue(messages(Level.WARN).isEmpty(), "no log file yet: nothing to read");
  }

  @Test
  @DisplayName("because returns the call's result")
  void becauseReturns() {
    assertEquals("x", CloudGate.because("r", () -> "x"));
  }

  @Test
  @DisplayName("a spend of exactly the budget blocks; a new day unblocks without a status call")
  void exactBudgetAndNewDay() {
    props.setEnabled(true);
    props.setDailyBudgetUsd(0.007);
    final CloudGate gate = gate();
    gate.record("p", "claude-sonnet-5-5", 1000, 500, 0, 0, System.nanoTime(), null);
    assertFalse(gate.allowed(), "0.007 of 0.007 is spent");
    clock.advance(Duration.ofDays(1));
    assertNull(gate.blockReason());
  }

  @Test
  @DisplayName("a refusal is counted and put on the current span")
  void refusalMetered() {
    final SimpleTracer tracer = new SimpleTracer();
    Spans.use(tracer);
    final CloudGate gate = gate();
    try (Spans.OpenSpan ignored = Spans.open("chat")) {
      try {
        gate.check("Prov");
      } catch (CloudBlockedException expected) {
        // refused: cloud calls are off
      }
    }
    assertEquals(1, count("refused"));
    final SimpleSpan span = tracer.getSpans().getFirst();
    assertTrue(
        span.getEvents().stream().anyMatch(e -> e.getValue().equals("cloud refused: Prov")),
        span.getEvents().toString());
  }

  @Test
  @DisplayName("guard returns the cloud reply itself")
  void guardReturnsReply() {
    props.setEnabled(true);
    final JsonNode reply = mapper.createObjectNode().put("ok", true);
    assertSame(reply, gate().guard("raw", CLOUD, "m", 1, () -> reply));
  }

  @Test
  @DisplayName("the call's time is measured from its start")
  void millis() {
    props.setEnabled(true);
    final CloudGate gate = gate();
    gate.record("p", "m", 1, 1, 0, 0, System.nanoTime() - 5_000_000_000L, null);
    final long millis = gate.status().recent().get(0).millis();
    assertTrue(millis >= 5000 && millis < 65_000, "millis " + millis);
  }

  @Test
  @DisplayName("only input reported: both counts are estimated")
  void onlyInputReported() {
    props.setEnabled(true);
    final CloudGate gate = gate();
    gate.record("p", "m", null, 5, 9, 3, System.nanoTime(), null);
    final CloudGate.Call call = gate.status().recent().get(0);
    assertTrue(call.estimated());
    assertEquals(9, call.inputTokens());
    assertEquals(3, call.outputTokens());
  }

  @Test
  @DisplayName("a call recorded on a new day starts the day's spend afresh")
  void recordRollsOver() {
    props.setEnabled(true);
    props.setDailyBudgetUsd(0);
    final CloudGate gate = gate();
    gate.record("p", "claude-sonnet-5-5", 1000, 500, 0, 0, System.nanoTime(), null);
    clock.advance(Duration.ofDays(1));
    gate.record("p", "claude-sonnet-5-5", 1000, 0, 0, 0, System.nanoTime(), null);
    assertEquals(0.002, gate.status().spentTodayUsd(), 1e-12);
    assertEquals(1, gate.status().callsToday());
  }

  @Test
  @DisplayName("a call is metered, tagged on the span, traced and logged")
  void recordObserved() {
    final SimpleTracer tracer = new SimpleTracer();
    Spans.use(tracer);
    props.setEnabled(true);
    props.setDailyBudgetUsd(0);
    final CloudGate gate = gate();
    logs.list.clear();
    final AtomicReference<RequestTrace.Seen> seen = new AtomicReference<>();
    RequestTrace.during(
        null,
        "s",
        "p",
        "m",
        () -> {
          try (Spans.OpenSpan ignored = Spans.open("chat")) {
            gate.record("Prov", "claude-sonnet-5-5", 1000, 500, 0, 0, System.nanoTime(), null);
          }
          seen.set(RequestTrace.seen());
        });
    assertEquals("cloud", seen.get().node());
    assertEquals("claude-sonnet-5-5", seen.get().model());
    assertEquals(1, count("ok"));
    final var tags = tracer.getSpans().getFirst().getTags();
    assertEquals("Prov", tags.get("cloud.provider"));
    assertEquals("claude-sonnet-5-5", tags.get("cloud.model"));
    assertEquals("0.0070", tags.get("cloud.cost_usd"));
    final String line = messages(Level.INFO).get(0);
    assertTrue(line.contains("tokens=1000/500 cost"), line);
    assertTrue(line.endsWith("/no cap"), line);

    logs.list.clear();
    gate.record("Prov", "m", null, null, 4, 2, System.nanoTime(), "boom");
    assertEquals(1, count("error"));
    final String failed = messages(Level.INFO).get(0);
    assertTrue(failed.contains("tokens=4/2 (estimated)"), failed);
    assertTrue(failed.endsWith(" error=boom"), failed);

    logs.list.clear();
    props.setDailyBudgetUsd(1);
    gate.record("Prov", "m", 1, 1, 0, 0, System.nanoTime(), null);
    assertTrue(messages(Level.INFO).get(0).endsWith("/$1.0"), messages(Level.INFO).toString());
  }

  @Test
  @DisplayName("remaining budget: NaN without a cap, never below 0, full again on a new day")
  void remaining() {
    props.setEnabled(true);
    props.setDailyBudgetUsd(0);
    assertTrue(Double.isNaN(gate().remainingUsd()));
    props.setDailyBudgetUsd(-1);
    assertTrue(Double.isNaN(gate().remainingUsd()));
    props.setDailyBudgetUsd(0.01);
    final CloudGate gate = gate();
    assertEquals(0.01, gate.remainingUsd(), 1e-12);
    gate.record("p", "claude-sonnet-5-5", 1000, 500, 0, 0, System.nanoTime(), null);
    assertEquals(0.003, gate.remainingUsd(), 1e-12);
    gate.record("p", "claude-sonnet-5-5", 1000, 500, 0, 0, System.nanoTime(), null);
    assertEquals(0.0, gate.remainingUsd(), 0.0);
    clock.advance(Duration.ofDays(1));
    assertEquals(0.01, gate.remainingUsd(), 1e-12);
  }

  @Test
  @DisplayName("status rolls the day over even while cloud calls are off")
  void statusRollsOverWhenOff() {
    final CloudGate gate = gate();
    gate.record("p", "m", 1, 1, 0, 0, System.nanoTime(), null);
    assertEquals(1, gate.status().callsToday());
    clock.advance(Duration.ofDays(1));
    assertEquals(0, gate.status().callsToday());
    assertEquals(0.0, gate.status().spentTodayUsd(), 0.0);
  }

  @Test
  @DisplayName("the longest matching price key wins whatever the order")
  void longestKeyFirst() {
    final CloudGate gate = gate();
    assertArrayEquals(new double[] {2, 10}, gate.price("claude-sonnet-5-5-x"));
    assertArrayEquals(new double[] {3, 15}, gate.price("claude-sonnet-4"));
    assertArrayEquals(new double[] {10, 50}, gate.price("gpt-5"));
    assertArrayEquals(new double[] {10, 50}, gate.price(null));
  }
}
