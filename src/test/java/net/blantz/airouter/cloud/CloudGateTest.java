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
package net.blantz.airouter.cloud;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.tracing.test.simple.SimpleSpan;
import io.micrometer.tracing.test.simple.SimpleTracer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import net.blantz.airouter.feedback.RequestTrace;
import net.blantz.airouter.metrics.Spans;
import net.blantz.cloudchat.ChatTurn;
import net.blantz.cloudchat.CloudChatException;
import net.blantz.cloudchat.CloudChatProvider;
import net.blantz.cloudchat.CloudChatRequest;
import net.blantz.cloudchat.CloudChatResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

@DisplayName("CloudGate")
class CloudGateTest {

  /** A public IP literal: never on the LAN, and no DNS lookup needed. */
  private static final String CLOUD = "https://8.8.8.8/v1/messages";

  private static final String LAN = "http://127.0.0.1:9/v1/messages";

  @TempDir Path dir;

  private final ObjectMapper mapper = new ObjectMapper();
  private final MutableClock clock = new MutableClock(Instant.parse("2026-11-10T12:00:00Z"));
  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
  private final Logger logger = (Logger) LoggerFactory.getLogger(CloudGate.class);
  private Level level;
  private CloudProperties props;

  /** A clock the test can move. */
  static final class MutableClock extends Clock {
    private Instant now;

    MutableClock(final Instant now) {
      this.now = now;
    }

    void advance(final Duration d) {
      now = now.plus(d);
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(final ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return now;
    }
  }

  /** Answers with fixed usage, or fails. */
  private static final class Fake implements CloudChatProvider {
    final AtomicInteger calls = new AtomicInteger();
    Integer in = 1000;
    Integer out = 500;
    RuntimeException failure;

    @Override
    public String name() {
      return "Fake API";
    }

    @Override
    public CloudChatResponse send(final CloudChatRequest request) {
      calls.incrementAndGet();
      if (failure != null) throw failure;
      return new CloudChatResponse("answer!!", "end_turn", in, out);
    }
  }

  @BeforeEach
  void setUp() {
    props = new CloudProperties();
    props.setLogFile(dir.resolve("logs/cloud.jsonl").toString());
    props.getPrices().put("claude-sonnet", "3,15");
    props.getPrices().put("claude-sonnet-5-5", "2,10");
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

  /** What the gate logged at a level, oldest first. */
  private List<String> logged(final Level at) {
    return logs.list.stream()
        .filter(e -> e.getLevel() == at)
        .map(ILoggingEvent::getFormattedMessage)
        .toList();
  }

  /** How many cloud calls the meter counted with an outcome. */
  private double counted(final String outcome) {
    final var c = registry.find("router.cloud.calls").tag("outcome", outcome).counter();
    return c == null ? 0 : c.count();
  }

  private static CloudChatRequest request(final String model) {
    return CloudChatRequest.of(model, "sys!", List.of(ChatTurn.user("earlier")), "question");
  }

  @Test
  @DisplayName("off by default: a cloud call is refused before it is sent; a LAN call is not")
  void offByDefault() {
    final CloudGate gate = gate();
    final Fake fake = new Fake();
    final CloudBlockedException e =
        assertThrows(
            CloudBlockedException.class,
            () -> gate.wrap(fake, CLOUD).send(request("claude-sonnet-5-5")));
    assertEquals(
        "Fake API was not called: cloud calls are off (cluster.cloud.enabled=false)",
        e.getMessage());
    assertEquals(0, fake.calls.get());
    assertEquals("answer!!", gate.wrap(fake, LAN).send(request("m")).text());
    assertEquals("Fake API", gate.wrap(fake, CLOUD).name());
    assertEquals(0, gate.status().callsToday(), "LAN calls are not recorded");
    assertFalse(gate.allowed());
  }

  @Test
  @DisplayName("the startup line says whether cloud calls are on")
  void theStartupLineSaysWhetherCloudCallsAreOn() {
    gate();
    assertTrue(logged(Level.INFO).get(0).contains("cloud calls OFF"), logs.list.toString());
    logs.list.clear();
    props.setEnabled(true);
    gate();
    assertTrue(logged(Level.INFO).get(0).contains("cloud calls ON"), logs.list.toString());
    assertTrue(logged(Level.WARN).isEmpty(), "no log file yet: nothing to read");
  }

  @Test
  @DisplayName("a refused call is counted and put on the current span")
  void aRefusedCallIsCountedAndPutOnTheSpan() {
    final SimpleTracer tracer = new SimpleTracer();
    Spans.use(tracer);
    final CloudGate gate = gate();
    final CloudChatProvider gated = gate.wrap(new Fake(), CLOUD);
    try (Spans.OpenSpan ignored = Spans.open("chat")) {
      assertThrows(CloudBlockedException.class, () -> gated.send(request("m")));
    }
    assertEquals(1, counted("refused"));
    final SimpleSpan span = tracer.getSpans().getFirst();
    assertTrue(
        span.getEvents().stream().anyMatch(e -> e.getValue().equals("cloud refused: Fake API")),
        span.getEvents().toString());
  }

  @Test
  @DisplayName("on: calls are priced by the longest model prefix, logged, and capped per day")
  void budget() throws Exception {
    props.setEnabled(true);
    props.setDailyBudgetUsd(0.01);
    final CloudGate gate = gate();
    final Fake fake = new Fake();
    final CloudChatProvider gated = gate.wrap(fake, CLOUD);
    CloudGate.because("requested", () -> gated.send(request("claude-sonnet-5-5")));
    // 1000 * 2 + 500 * 10 = 7000 per million
    assertEquals(0.007, gate.status().spentTodayUsd(), 1e-9);
    assertTrue(gate.allowed());
    gated.send(request("claude-sonnet-5-5"));
    final CloudBlockedException e =
        assertThrows(CloudBlockedException.class, () -> gated.send(request("claude-sonnet-5-5")));
    assertTrue(e.getMessage().contains("today's cloud budget of $0.01 is spent"), e.getMessage());

    final List<String> lines = Files.readAllLines(Path.of(props.getLogFile()));
    assertEquals(2, lines.size());
    final JsonNode first = mapper.readTree(lines.get(0));
    assertEquals("requested", first.path("reason").asText());
    assertEquals("unspecified", mapper.readTree(lines.get(1)).path("reason").asText());
    assertEquals(1000, first.path("inputTokens").asInt());
    assertFalse(first.path("estimated").asBoolean());
    assertTrue(first.path("error").isNull());
    assertFalse(lines.get(0).contains("question"), "no prompt text in the log");

    final CloudGate.Status status = gate.status();
    assertEquals(2, status.callsToday());
    assertEquals("claude-sonnet-5-5", status.recent().get(0).model());
    assertTrue(status.blocked().startsWith("today's cloud budget"));
    assertEquals("anthropic", status.escalateTo());
  }

  @Test
  @DisplayName("a spend of exactly the budget blocks; the next day's first call is let through")
  void aSpendOfExactlyTheBudgetBlocksUntilTheNextDay() {
    props.setEnabled(true);
    props.setDailyBudgetUsd(0.007);
    final CloudGate gate = gate();
    gate.wrap(new Fake(), CLOUD).send(request("claude-sonnet-5-5"));
    assertFalse(gate.allowed(), "0.007 of 0.007 is spent");
    clock.advance(Duration.ofDays(1));
    assertNull(gate.blockReason());
  }

  @Test
  @DisplayName("remaining budget: NaN without a cap, never below 0, full again on a new day")
  void whatTheBudgetHasLeft() {
    props.setEnabled(true);
    props.setDailyBudgetUsd(0);
    assertTrue(Double.isNaN(gate().remainingUsd()));
    props.setDailyBudgetUsd(-1);
    assertTrue(Double.isNaN(gate().remainingUsd()));
    props.setDailyBudgetUsd(0.01);
    final CloudGate gate = gate();
    final CloudChatProvider gated = gate.wrap(new Fake(), CLOUD);
    assertEquals(0.01, gate.remainingUsd(), 1e-12);
    gated.send(request("claude-sonnet-5-5"));
    assertEquals(0.003, gate.remainingUsd(), 1e-12);
    gated.send(request("claude-sonnet-5-5"));
    assertEquals(0.0, gate.remainingUsd(), 0.0);
    clock.advance(Duration.ofDays(1));
    assertEquals(0.01, gate.remainingUsd(), 1e-12);
  }

  @Test
  @DisplayName("a call is metered, tagged on the span, put on the request's trace and logged")
  void aCallIsMeteredTaggedTracedAndLogged() {
    final SimpleTracer tracer = new SimpleTracer();
    Spans.use(tracer);
    props.setEnabled(true);
    props.setDailyBudgetUsd(0);
    final CloudGate gate = gate();
    final Fake fake = new Fake();
    final CloudChatProvider gated = gate.wrap(fake, CLOUD);
    logs.list.clear();
    final AtomicReference<RequestTrace.Seen> seen = new AtomicReference<>();
    RequestTrace.during(
        null,
        "s",
        "p",
        "m",
        () -> {
          try (Spans.OpenSpan ignored = Spans.open("chat")) {
            gated.send(request("claude-sonnet-5-5"));
          }
          seen.set(RequestTrace.seen());
        });
    assertEquals("cloud", seen.get().node());
    assertEquals("claude-sonnet-5-5", seen.get().model());
    assertEquals(1, counted("ok"));
    final var tags = tracer.getSpans().getFirst().getTags();
    assertEquals("Fake API", tags.get("cloud.provider"));
    assertEquals("claude-sonnet-5-5", tags.get("cloud.model"));
    assertEquals("0.0070", tags.get("cloud.cost_usd"));
    final String line = logged(Level.INFO).get(0);
    assertTrue(line.contains("tokens=1000/500 cost"), line);
    assertTrue(line.endsWith("/no cap"), line);

    // A failed call: its tokens are an estimate, and the line ends with what went wrong.
    logs.list.clear();
    fake.failure = new CloudChatException("boom", null);
    assertThrows(CloudChatException.class, () -> gated.send(request("m")));
    assertEquals(1, counted("error"));
    final String failed = logged(Level.INFO).get(0);
    assertTrue(failed.contains("tokens=5/0 (estimated)"), failed);
    assertTrue(failed.endsWith(" error=boom"), failed);

    logs.list.clear();
    fake.failure = null;
    props.setDailyBudgetUsd(1);
    gated.send(request("m"));
    assertTrue(logged(Level.INFO).get(0).endsWith("/$1.0"), logged(Level.INFO).toString());
  }

  @Test
  @DisplayName("the call's time is measured from its start")
  void aCallsTimeIsMeasuredFromItsStart() {
    props.setEnabled(true);
    final CloudGate gate = gate();
    gate.record("p", "m", 1, 1, 0, 0, System.nanoTime() - 5_000_000_000L, null);
    final long millis = gate.status().recent().get(0).millis();
    assertTrue(millis >= 5000 && millis < 65_000, "millis " + millis);
  }

  @Test
  @DisplayName("today's spend survives a restart; other days, bad lines and a new day do not count")
  void restartAndRollOver() throws Exception {
    props.setEnabled(true);
    final Path log = Path.of(props.getLogFile());
    Files.createDirectories(log.getParent());
    Files.writeString(
        log,
        "{\"at\":\"2026-11-09T23:00:00Z\",\"costUsd\":5.0}\n"
            + "not json\n"
            + "{\"at\":\"2026-11-10T01:00:00Z\",\"provider\":\"P\",\"model\":\"m\",\"reason\":\"r\","
            + "\"inputTokens\":1,\"outputTokens\":2,\"estimated\":true,\"costUsd\":0.25,"
            + "\"millis\":3,\"error\":\"boom\"}\n"
            + "{\"at\":\"2026-11-10T02:00:00Z\",\"costUsd\":0.5}\n");
    final CloudGate gate = gate();
    assertEquals(0.75, gate.status().spentTodayUsd(), 1e-9);
    assertEquals(2, gate.status().callsToday());
    assertEquals("boom", gate.status().recent().get(1).error());
    assertNull(gate.status().recent().get(0).error());

    clock.advance(Duration.ofDays(1));
    assertEquals(0, gate.status().spentTodayUsd());
    assertEquals(0, gate.status().callsToday());
  }

  @Test
  @DisplayName("a call on a new day starts the day's spend afresh")
  void aCallOnANewDayStartsTheSpendAfresh() {
    props.setEnabled(true);
    props.setDailyBudgetUsd(0);
    final CloudGate gate = gate();
    gate.record("p", "claude-sonnet-5-5", 1000, 500, 0, 0, System.nanoTime(), null);
    clock.advance(Duration.ofDays(1));
    // Recorded directly, so nothing else has looked at the clock since the day changed.
    gate.record("p", "claude-sonnet-5-5", 1000, 0, 0, 0, System.nanoTime(), null);
    assertEquals(0.002, gate.status().spentTodayUsd(), 1e-12);
    assertEquals(1, gate.status().callsToday());
  }

  @Test
  @DisplayName("the status starts a new day even while cloud calls are off")
  void theStatusStartsANewDayWhileCloudCallsAreOff() {
    props.setEnabled(true);
    final CloudGate gate = gate();
    gate.wrap(new Fake(), CLOUD).send(request("m"));
    props.setEnabled(false);
    assertEquals(1, gate.status().callsToday());
    clock.advance(Duration.ofDays(1));
    assertEquals(0, gate.status().callsToday());
    assertEquals(0.0, gate.status().spentTodayUsd(), 0.0);
  }

  @Test
  @DisplayName("an unreadable log is skipped; an unwritable one does not fail the call")
  void logFailures() throws Exception {
    props.setEnabled(true);
    final Path log = Path.of(props.getLogFile());
    Files.createDirectories(log.getParent());
    Files.write(log, new byte[] {(byte) 0xff, (byte) 0xfe, '\n'});
    assertEquals(0, gate().status().spentTodayUsd(), "malformed UTF-8 is skipped");

    props.setLogFile(dir.toString());
    final CloudGate gate = gate();
    assertEquals("answer!!", gate.wrap(new Fake(), CLOUD).send(request("x")).text());
    assertEquals(1, gate.status().callsToday());
  }

  @Test
  @DisplayName(
      "usage not fully reported: tokens are estimated; a failed call is recorded and rethrown")
  void estimatesAndFailures() {
    props.setEnabled(true);
    props.setDailyBudgetUsd(0);
    final CloudGate gate = gate();
    final Fake fake = new Fake();
    fake.out = null;
    gate.wrap(fake, CLOUD).send(request("other-model"));
    final CloudGate.Call call = gate.status().recent().get(0);
    assertTrue(call.estimated());
    // "sys!" 1 + "question" 2 + "earlier" 2 = 5 in; "answer!!" 2 out; default price 10,50
    assertEquals(5, call.inputTokens());
    assertEquals(2, call.outputTokens());
    assertEquals((5 * 10 + 2 * 50) / 1_000_000.0, call.costUsd(), 1e-12);

    // Half a report is no report: with only the output count, both are estimated too.
    fake.in = null;
    fake.out = 500;
    gate.wrap(fake, CLOUD).send(request("other-model"));
    final CloudGate.Call half = gate.status().recent().get(0);
    assertTrue(half.estimated());
    assertEquals(5, half.inputTokens());
    assertEquals(2, half.outputTokens());

    fake.failure = new CloudChatException("Fake API error (HTTP 500)", null);
    assertThrows(CloudChatException.class, () -> gate.wrap(fake, CLOUD).send(request("m")));
    final CloudGate.Call failed = gate.status().recent().get(0);
    assertEquals("Fake API error (HTTP 500)", failed.error());
    assertEquals(0, failed.outputTokens());
    assertNull(gate.status().blocked(), "no cap");
  }

  @Test
  @DisplayName("only the newest calls are kept for the status")
  void recentIsCapped() {
    props.setEnabled(true);
    props.setDailyBudgetUsd(0);
    final CloudGate gate = gate();
    final CloudChatProvider gated = gate.wrap(new Fake(), CLOUD);
    for (int i = 0; i < CloudGate.RECENT + 3; i++) gated.send(request("m"));
    assertEquals(CloudGate.RECENT, gate.status().recent().size());
    assertEquals(CloudGate.RECENT + 3, gate.status().callsToday());
    assertEquals(CloudGate.RECENT, new CloudGate(props, mapper, clock).status().recent().size());
  }

  @Test
  @DisplayName(
      "because: the reason applies inside the call and nests; the call's result is returned")
  void because() {
    assertEquals("x", CloudGate.because("r", () -> "x"));
    props.setEnabled(true);
    final CloudGate gate = gate();
    final CloudChatProvider gated = gate.wrap(new Fake(), CLOUD);
    CloudGate.because(
        "outer",
        () -> {
          CloudGate.because("inner", () -> gated.send(request("m")));
          return gated.send(request("m"));
        });
    gated.send(request("m"));
    final List<CloudGate.Call> recent = gate.status().recent();
    assertEquals("unspecified", recent.get(0).reason());
    assertEquals("outer", recent.get(1).reason());
    assertEquals("inner", recent.get(2).reason());
  }

  @Test
  @DisplayName("guard: LAN passes, cloud is checked and charged from OpenAI or Ollama counts")
  void guard() {
    final CloudGate gate = gate();
    final JsonNode reply = mapper.createObjectNode().put("ok", true);
    assertSame(reply, gate.guard("raw", LAN, "m", 9, () -> reply));
    assertThrows(CloudBlockedException.class, () -> gate.guard("raw", CLOUD, "m", 9, () -> reply));

    props.setEnabled(true);
    final JsonNode openAi =
        mapper.createObjectNode().set("usage", mapper.createObjectNode().put("prompt_tokens", 7));
    ((com.fasterxml.jackson.databind.node.ObjectNode) openAi.path("usage"))
        .put("completion_tokens", 3);
    gate.guard("raw", CLOUD, "m", 9, () -> openAi);
    assertEquals(7, gate.status().recent().get(0).inputTokens());

    final JsonNode ollama =
        mapper.createObjectNode().put("prompt_eval_count", 4).put("eval_count", 2);
    gate.guard("raw", CLOUD, "m", 9, () -> ollama);
    assertEquals(2, gate.status().recent().get(0).outputTokens());

    assertSame(reply, gate.guard("raw", CLOUD, "m", 9, () -> reply));
    assertTrue(gate.status().recent().get(0).estimated());
    assertEquals(9, gate.status().recent().get(0).inputTokens());

    assertThrows(
        IllegalStateException.class,
        () ->
            gate.guard(
                "raw",
                CLOUD,
                "m",
                9,
                () -> {
                  throw new IllegalStateException("down");
                }));
    assertEquals("down", gate.status().recent().get(0).error());
  }

  @Test
  @DisplayName("prices: longest prefix, the default, and a malformed price falls back")
  void prices() {
    final CloudGate gate = gate();
    assertArrayEquals(new double[] {2, 10}, gate.price("claude-sonnet-5-5"));
    assertArrayEquals(new double[] {3, 15}, gate.price("claude-sonnet-4-6"));
    assertArrayEquals(new double[] {10, 50}, gate.price("gpt"));
    assertArrayEquals(new double[] {10, 50}, gate.price(null));
    props.getPrices().put("bad", "x");
    assertArrayEquals(new double[] {10, 50}, gate.price("bad-model"));

    // The longest matching key wins whichever one the configuration lists first.
    props.getPrices().clear();
    props.getPrices().put("claude-sonnet-5-5", "2,10");
    props.getPrices().put("claude-sonnet", "3,15");
    assertArrayEquals(new double[] {2, 10}, gate.price("claude-sonnet-5-5-x"));
    assertArrayEquals(new double[] {3, 15}, gate.price("claude-sonnet-4"));
    assertArrayEquals(new double[] {10, 50}, gate.price("gpt-5"));
  }

  @Test
  @DisplayName(
      "isLan: loopback, private and ULA addresses; public, unresolvable, malformed are not")
  void isLan() {
    assertTrue(CloudGate.isLan("http://127.0.0.1:8080/x"));
    assertTrue(CloudGate.isLan("http://10.0.1.246:11434"));
    assertTrue(CloudGate.isLan("http://192.168.1.2"));
    assertTrue(CloudGate.isLan("http://[::1]:80/"));
    assertTrue(CloudGate.isLan("http://[fd12::1]/"));
    assertTrue(CloudGate.isLan("http://localhost:1"));
    assertFalse(CloudGate.isLan("http://[2001:4860::8888]/"));
    assertFalse(CloudGate.isLan(CLOUD));
    assertFalse(CloudGate.isLan("http://no-such-host.invalid/"));
    assertFalse(CloudGate.isLan("not a url"));
    assertFalse(CloudGate.isLan("mailto:x@y"));
  }

  @Test
  @DisplayName("escalateTo is lower-cased; null is none; tokens() rounds up")
  void misc() {
    props.setEscalateTo(" Gemini ");
    assertEquals("gemini", gate().escalateTo());
    props.setEscalateTo(null);
    assertEquals("none", gate().escalateTo());
    assertEquals(0, CloudGate.tokens(null));
    assertEquals(2, CloudGate.tokens("abcde"));
    assertEquals(
        "cloud calls are off (cluster.cloud.enabled=false)",
        new CloudStatusController(gate(), null).status().blocked());
  }

  @Test
  @DisplayName("the Spring constructor uses the system clock")
  void springConstructor() {
    assertEquals(0, new CloudGate(props, mapper).status().callsToday());
  }

  // ── Ai-router#54: what each model answered today, parking, the first-token limit ──

  @Test
  @DisplayName("usage counts answered calls and their tokens by provider and model, not failures")
  void usage() {
    props.setEnabled(true);
    final CloudGate gate = gate();
    final Fake fake = new Fake();
    final CloudChatProvider gated = gate.wrap(fake, CLOUD);
    gated.send(CloudChatRequest.of("model-a", null, null, "q"));
    gated.send(CloudChatRequest.of("model-a", null, null, "q"));
    gated.send(CloudChatRequest.of("model-b", null, null, "q"));
    fake.failure = new CloudChatException("Fake API error (HTTP 500)", 500, null);
    assertThrows(
        CloudChatException.class,
        () -> gated.send(CloudChatRequest.of("model-a", null, null, "q")));

    final List<CloudGate.Usage> expected =
        List.of(
            new CloudGate.Usage("Fake API", "model-a", 2, 3000),
            new CloudGate.Usage("Fake API", "model-b", 1, 1500));
    assertEquals(expected, gate.usage());
    assertEquals(expected, gate.status().usage());
    assertEquals(expected, gate().usage(), "read back from the log after a restart");

    clock.advance(Duration.ofHours(12));
    assertTrue(gate.usage().isEmpty(), "a new day starts at nothing");
    assertTrue(gate().usage().isEmpty(), "and yesterday's lines are not read back");
  }

  @Test
  @DisplayName("a gated call tells the limits how it went: a failure parks, an answer clears")
  void reportsToLimits() {
    props.setEnabled(true);
    final CloudGate gate = gate();
    final Fake fake = new Fake();
    final CloudChatProvider gated = gate.wrap(fake, CLOUD);
    fake.failure =
        new CloudChatException(
            "Fake API error (HTTP 429: busy)",
            429,
            new net.blantz.cloudchat.RateLimit(Duration.ofSeconds(30), java.util.Map.of()),
            null);
    assertThrows(
        CloudChatException.class, () -> gated.send(CloudChatRequest.of("m", null, null, "q")));

    final CloudLimits.Parked parked = gate.limits().parked("Fake API", "m");
    assertEquals(clock.instant().plusSeconds(30), parked.until());
    assertEquals(List.of(parked), gate.status().parked());

    fake.failure = null;
    gated.send(CloudChatRequest.of("m", null, null, "q"));
    assertNull(gate.limits().parked("Fake API", "m"));
    assertTrue(gate.status().parked().isEmpty());
  }

  @Test
  @DisplayName("a LAN provider reports nothing: its failures park no one")
  void lanReportsNothing() {
    final CloudGate gate = gate();
    final Fake fake = new Fake();
    fake.failure = new CloudChatException("Fake API error (HTTP 500)", 500, null);
    assertThrows(
        CloudChatException.class,
        () -> gate.wrap(fake, LAN).send(CloudChatRequest.of("m", null, null, "q")));
    assertNull(gate.limits().parked("Fake API", "m"));
    assertTrue(gate.usage().isEmpty());
  }

  @Test
  @DisplayName("the first-token limit is for hosts outside the LAN, and off at zero or less")
  void firstTokenFor() {
    final CloudGate gate = gate();
    assertEquals(Duration.ofSeconds(20), gate.firstTokenFor(CLOUD));
    assertNull(gate.firstTokenFor(LAN));
    props.setFirstTokenTimeout(Duration.ofSeconds(7));
    assertEquals(Duration.ofSeconds(7), gate.firstTokenFor(CLOUD));
    props.setFirstTokenTimeout(Duration.ofMillis(1));
    assertEquals(Duration.ofMillis(1), gate.firstTokenFor(CLOUD));
    for (final Duration off : new Duration[] {Duration.ZERO, Duration.ofSeconds(-1), null}) {
      props.setFirstTokenTimeout(off);
      assertNull(gate.firstTokenFor(CLOUD));
    }
  }
}
