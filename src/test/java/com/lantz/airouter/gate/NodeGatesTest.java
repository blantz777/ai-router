package com.lantz.airouter.gate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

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

  @Test
  @DisplayName("addresses: host:port, default ports, junk is null")
  void address() {
    assertEquals("10.0.1.246:11434", NodeGates.address("http://10.0.1.246:11434/api/chat"));
    assertEquals("defiant.blantz.net:80", NodeGates.address("http://Defiant.blantz.net/x"));
    assertEquals("example.com:443", NodeGates.address(" https://example.com "));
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
  }

  @Test
  @DisplayName(
      "spans: the wait (failed when the line is full) and the call until its permit closes")
  void spans() throws Exception {
    final io.micrometer.tracing.test.simple.SimpleTracer tracer =
        new io.micrometer.tracing.test.simple.SimpleTracer();
    com.lantz.airouter.metrics.Spans.use(tracer);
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
      com.lantz.airouter.metrics.Spans.use(null);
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
