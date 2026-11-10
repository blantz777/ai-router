package com.lantz.airouter.cloud;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lantz.cloudchat.ChatTurn;
import com.lantz.cloudchat.CloudChatException;
import com.lantz.cloudchat.CloudChatProvider;
import com.lantz.cloudchat.CloudChatRequest;
import com.lantz.cloudchat.CloudChatResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@DisplayName("CloudGate")
class CloudGateTest {

  /** A public IP literal: never on the LAN, and no DNS lookup needed. */
  private static final String CLOUD = "https://8.8.8.8/v1/messages";

  private static final String LAN = "http://127.0.0.1:9/v1/messages";

  @TempDir Path dir;

  private final ObjectMapper mapper = new ObjectMapper();
  private final MutableClock clock = new MutableClock(Instant.parse("2026-11-10T12:00:00Z"));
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
  }

  private CloudGate gate() {
    return new CloudGate(props, mapper, clock);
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
  @DisplayName("no usage reported: tokens are estimated; a failed call is recorded and rethrown")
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
  @DisplayName("because: the reason applies inside the call and nests")
  void because() {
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

    gate.guard("raw", CLOUD, "m", 9, () -> reply);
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
        new CloudStatusController(gate()).status().blocked());
  }

  @Test
  @DisplayName("the Spring constructor uses the system clock")
  void springConstructor() {
    assertEquals(0, new CloudGate(props, mapper).status().callsToday());
  }
}
