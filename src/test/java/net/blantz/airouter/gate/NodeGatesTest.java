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
package net.blantz.airouter.gate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import net.blantz.airouter.feedback.RequestTrace;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

@DisplayName("NodeGates")
class NodeGatesTest {

  static GateProperties properties() {
    final GateProperties p = new GateProperties();
    p.getOllama().put("ultra64", node("http://10.0.1.246:11434"));
    p.getOllama().put("m2max", node("http://10.0.1.247:11434"));
    p.getOllama().put("off", node(" "));
    final GateProperties.Limits limits = new GateProperties.Limits();
    limits.setSlotsPerModel(2);
    limits.setMaxInFlight(3);
    limits.setMaxWait(Duration.ofMillis(50));
    p.getNode().put("ultra64", limits);
    return p;
  }

  static GateProperties.OllamaNode node(final String url) {
    final GateProperties.OllamaNode n = new GateProperties.OllamaNode();
    n.setUrl(url);
    n.setGatewayUrl("http://router/ollama/x");
    return n;
  }

  private static final String M2 = "http://10.0.1.247:11434";

  private static void await(final BooleanSupplier condition) throws InterruptedException {
    final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() > deadline) throw new AssertionError("timed out");
      Thread.sleep(5);
    }
  }

  @Test
  @DisplayName("addresses: host:port, default ports, junk is null")
  void address() {
    assertEquals("10.0.1.246:11434", NodeGates.address("http://10.0.1.246:11434/api/chat"));
    assertEquals("defiant.blantz.net:80", NodeGates.address("http://Defiant.blantz.net/x"));
    assertEquals("example.com:443", NodeGates.address(" https://example.com "));
    assertEquals("h:0", NodeGates.address("http://h:0/x"), "a port given as 0 is kept");
    assertNull(NodeGates.address(null));
    assertNull(NodeGates.address(""));
    assertNull(NodeGates.address("not-a-url"));
    assertNull(NodeGates.address("http://bad host/"));
  }

  @Test
  @DisplayName("one gate per node with a URL, limits from cluster.node.<id>")
  void gatesFromProperties() {
    final NodeGates gates = new NodeGates(properties(), new SimpleMeterRegistry());
    final NodeGate ultra = gates.gate("ultra64").orElseThrow();
    assertEquals(2, ultra.settings().slotsPerModel());
    assertEquals(3, ultra.settings().maxInFlight());
    final NodeGate m2 = gates.gate("m2max").orElseThrow();
    assertEquals(1, m2.settings().slotsPerModel());
    assertEquals(Duration.ofMinutes(10), m2.settings().maxWait());
    assertEquals(Duration.ofMinutes(5), m2.settings().starvationAfter());
    assertEquals(Duration.ofHours(1), m2.settings().maxHold());
    assertTrue(gates.gate("off").isEmpty());
    assertSame(m2, gates.forUrl("http://10.0.1.247:11434/v1/chat/completions").orElseThrow());
    assertTrue(gates.forUrl("https://api.anthropic.com/v1/messages").isEmpty());
    assertTrue(gates.forUrl(null).isEmpty());
    assertEquals(
        List.of("ultra64", "m2max"),
        gates.snapshot().stream().map(NodeGate.Snapshot::node).toList());
    assertEquals("http://router/ollama/x", properties().getOllama().get("m2max").getGatewayUrl());
  }

  @Test
  @DisplayName("a URL that is no node's passes at once")
  void ungatedUrl() throws Exception {
    final NodeGates gates = new NodeGates(properties(), new SimpleMeterRegistry());
    assertSame(NodeGate.NONE, gates.acquire("http://127.0.0.1:1976", "system", Priority.VISION));
    final NodeGates none = NodeGates.ungated();
    assertTrue(none.snapshot().isEmpty());
    assertTrue(none.gate("ultra64").isEmpty());
    assertSame(NodeGate.NONE, none.acquire("http://10.0.1.246:11434", "m", Priority.INTERACTIVE));
  }

  @Test
  @DisplayName("metrics: in flight per node, active and waiting per model, wait timer")
  void metrics() throws Exception {
    final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    final NodeGates gates = new NodeGates(properties(), meters);
    assertEquals(
        0.0, meters.get("router.chat.in.flight").tag("node", "m2max").gauge().value(), 0.0);

    try (NodeGate.Permit p =
        gates.acquire("http://10.0.1.247:11434", "qwen3.6:35b-mlx", Priority.VISION)) {
      assertEquals(
          1.0, meters.get("router.chat.in.flight").tag("node", "m2max").gauge().value(), 0.0);
      assertEquals(
          1.0,
          meters
              .get("router.gate.active")
              .tags("node", "m2max", "model", "qwen3.6:35b-mlx")
              .gauge()
              .value(),
          0.0);
      final NodeGate m2 = gates.gate("m2max").orElseThrow();
      // A second acquire of the same model registers nothing new.
      gates
          .acquire(gates.gate("ultra64").orElseThrow(), "qwen3.8:27b-mlx", Priority.BACKGROUND)
          .close();
      assertNotNull(m2);
    }
    assertEquals(
        0.0,
        meters
            .get("router.gate.waiting")
            .tags("node", "m2max", "model", "qwen3.6:35b-mlx", "priority", "vision")
            .gauge()
            .value(),
        0.0);
    assertEquals(
        0.0,
        meters
            .get("router.gate.oldest.wait")
            .tags("node", "m2max", "model", "qwen3.6:35b-mlx")
            .gauge()
            .value(),
        0.0);
    assertEquals(
        1,
        meters
            .get("router.gate.wait")
            .tags("node", "m2max", "priority", "vision", "outcome", "ran")
            .timer()
            .count());
    gates.acquire("http://10.0.1.247:11434", "qwen3.6:35b-mlx", Priority.VISION).close();
    assertEquals(
        2,
        meters
            .get("router.gate.wait")
            .tags("node", "m2max", "priority", "vision", "outcome", "ran")
            .timer()
            .count());
  }

  @Test
  @DisplayName("without a meter registry the gates still work")
  void noMeters() throws Exception {
    final NodeGates gates = new NodeGates(properties(), null, System::nanoTime);
    try (NodeGate.Permit p = gates.acquire("http://10.0.1.246:11434", "m", Priority.BACKGROUND)) {
      assertEquals(1, gates.gate("ultra64").orElseThrow().inFlight());
    }
    try (NodeGate.Permit a = gates.acquire("http://10.0.1.246:11434", "m", Priority.BACKGROUND);
        NodeGate.Permit b = gates.acquire("http://10.0.1.246:11434", "m", Priority.BACKGROUND)) {
      assertThrows(
          NodeBusyException.class,
          () -> gates.acquire("http://10.0.1.246:11434", "m", Priority.BACKGROUND));
    }
  }

  @Test
  @DisplayName("metered models per node are capped: client model names can't grow the meters")
  void meteredModelsAreCapped() throws Exception {
    final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    final NodeGates gates = new NodeGates(properties(), meters);
    final NodeGate m2 = gates.gate("m2max").orElseThrow();
    for (int i = 0; i < NodeGates.MAX_METERED_MODELS + 10; i++) {
      gates.acquire(m2, "junk-" + i, Priority.INTERACTIVE).close();
    }
    assertEquals(
        NodeGates.MAX_METERED_MODELS,
        meters.find("router.gate.active").tag("node", "m2max").gauges().size());
    // The cap is each node's own: another node's models are still metered.
    gates.acquire(gates.gate("ultra64").orElseThrow(), "x", Priority.INTERACTIVE).close();
    assertEquals(1, meters.find("router.gate.active").tag("node", "ultra64").gauges().size());
  }

  @Test
  @DisplayName("the waiting and oldest-wait gauges show a request in line")
  void gaugesShowARequestInLine() throws Exception {
    final AtomicLong clock = new AtomicLong(1_000);
    final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    final NodeGates gates = new NodeGates(properties(), meters, clock::get);
    final NodeGate m2 = gates.gate("m2max").orElseThrow();
    final NodeGate.Permit held = gates.acquire(M2, "m:1", Priority.INTERACTIVE);
    final Thread t =
        new Thread(
            () -> {
              try {
                gates.acquire(M2, "m:1", Priority.BACKGROUND).close();
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
            });
    t.start();
    await(() -> m2.waiting("m:1", Priority.BACKGROUND) == 1);
    clock.addAndGet(Duration.ofSeconds(3).toNanos());
    assertEquals(
        1.0,
        meters
            .get("router.gate.waiting")
            .tags("node", "m2max", "model", "m:1", "priority", "background")
            .gauge()
            .value(),
        0.0);
    assertEquals(
        3.0,
        meters.get("router.gate.oldest.wait").tags("node", "m2max", "model", "m:1").gauge().value(),
        0.001);
    held.close();
    t.join(5000);
    assertEquals(0, m2.inFlight());
  }

  @Test
  @DisplayName("a request is traced to the node it ran on")
  void aRequestIsTracedToItsNode() {
    final NodeGates gates = new NodeGates(properties(), null);
    final AtomicReference<String> node = new AtomicReference<>();
    RequestTrace.during(
        null,
        "s",
        "p",
        "m",
        () -> {
          try {
            gates.acquire(M2, "m", Priority.INTERACTIVE).close();
          } catch (InterruptedException e) {
            throw new IllegalStateException(e);
          }
          node.set(RequestTrace.seen().node());
        });
    assertEquals("m2max", node.get());
  }

  @Test
  @DisplayName("the startup line shows each node's cap, or none")
  void theStartupLineShowsEachNodesCap() {
    final Logger logger = (Logger) LoggerFactory.getLogger(NodeGates.class);
    final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    final Level level = logger.getLevel();
    logger.setLevel(Level.INFO);
    logs.start();
    logger.addAppender(logs);
    try {
      new NodeGates(properties(), null);
    } finally {
      logger.detachAppender(logs);
      logger.setLevel(level);
    }
    final List<String> lines = logs.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
    assertTrue(lines.get(0).contains("node cap 3,"), lines.toString());
    assertTrue(lines.get(1).contains("node cap none,"), lines.toString());
  }

  @Test
  @DisplayName(
      "spans: the wait (failed when the line is full) and the call until its permit closes")
  void spans() throws Exception {
    final io.micrometer.tracing.test.simple.SimpleTracer tracer =
        new io.micrometer.tracing.test.simple.SimpleTracer();
    net.blantz.airouter.metrics.Spans.use(tracer);
    try {
      final NodeGates gates = new NodeGates(properties(), null, System::nanoTime);
      final NodeGate.Permit p = gates.acquire("http://10.0.1.246:11434", "m", Priority.BACKGROUND);
      assertEquals(List.of("gate.wait", "model.call"), names(tracer));
      // SimpleSpan's end time is the epoch until it ends.
      assertEquals(java.time.Instant.EPOCH, tracer.getSpans().getLast().getEndTimestamp());
      p.close();
      p.close();
      assertTrue(tracer.getSpans().getLast().getEndTimestamp().isAfter(java.time.Instant.EPOCH));
      assertEquals("ultra64", tracer.getSpans().getLast().getTags().get("node"));

      tracer.getSpans().clear();
      try (NodeGate.Permit a = gates.acquire("http://10.0.1.246:11434", "m", Priority.BACKGROUND);
          NodeGate.Permit b = gates.acquire("http://10.0.1.246:11434", "m", Priority.BACKGROUND)) {
        assertThrows(
            NodeBusyException.class,
            () -> gates.acquire("http://10.0.1.246:11434", "m", Priority.BACKGROUND));
      }
      assertTrue(
          tracer.getSpans().stream().anyMatch(s -> s.getError() instanceof NodeBusyException),
          "the refused wait's span carries the error");
    } finally {
      net.blantz.airouter.metrics.Spans.use(null);
    }
  }

  private static List<String> names(final io.micrometer.tracing.test.simple.SimpleTracer tracer) {
    return tracer.getSpans().stream()
        .map(io.micrometer.tracing.test.simple.SimpleSpan::getName)
        .toList();
  }

  @Test
  @DisplayName("a model is reserved at its node's gate; a URL that is no node's has nothing to do")
  void reserves() throws Exception {
    final NodeGates gates = new NodeGates(properties(), new SimpleMeterRegistry());
    final NodeGate ultra = gates.gate("ultra64").orElseThrow();
    assertEquals(0, gates.queued("http://10.0.1.246:11434", "coder"));
    try (NodeGate.Permit out =
        gates.reserve("http://10.0.1.246:11434", "coder", Priority.BACKGROUND)) {
      assertTrue(ultra.reserved("coder"));
      final Thread waiting =
          new Thread(
              () -> {
                try (NodeGate.Permit p = ultra.acquire("coder", Priority.INTERACTIVE)) {
                  Thread.onSpinWait();
                } catch (InterruptedException | NodeBusyException e) {
                  Thread.currentThread().interrupt();
                }
              });
      waiting.start();
      final long deadline = System.nanoTime() + 5_000_000_000L;
      while (gates.queued("http://10.0.1.246:11434/api/chat", "coder") == 0) {
        assertTrue(System.nanoTime() < deadline, "the request waits in the line");
        Thread.sleep(2);
      }
      waiting.join(5000);
    }
    assertFalse(ultra.reserved("coder"));
    assertSame(NodeGate.NONE, gates.reserve("https://example.com", "coder", Priority.BACKGROUND));
    assertEquals(0, gates.queued("https://example.com", "coder"));
  }
}
