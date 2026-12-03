package com.lantz.airouter.gate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.lantz.airouter.feedback.RequestTrace;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

@DisplayName("NodeGates: the details")
class NodeGatesMutationTest {

  private static final String M2 = "http://10.0.1.247:11434";

  private static void await(final BooleanSupplier condition) throws InterruptedException {
    final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() > deadline) throw new AssertionError("timed out");
      Thread.sleep(5);
    }
  }

  @Test
  @DisplayName("an explicit port 0 is kept")
  void portZero() {
    assertEquals("h:0", NodeGates.address("http://h:0/x"));
  }

  @Test
  @DisplayName("the startup line shows the node cap, or none")
  void startupLine() {
    final Logger logger = (Logger) LoggerFactory.getLogger(NodeGates.class);
    final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    final Level level = logger.getLevel();
    logger.setLevel(Level.INFO);
    logs.start();
    logger.addAppender(logs);
    try {
      new NodeGates(NodeGatesTest.properties(), null);
    } finally {
      logger.detachAppender(logs);
      logger.setLevel(level);
    }
    final List<String> lines = logs.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
    assertTrue(lines.get(0).contains("node cap 3,"), lines.toString());
    assertTrue(lines.get(1).contains("node cap none,"), lines.toString());
  }

  @Test
  @DisplayName("a request is traced to the node it ran on")
  void tracedNode() {
    final NodeGates gates = new NodeGates(NodeGatesTest.properties(), null);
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
  @DisplayName("the metered-model cap is per node")
  void capPerNode() throws Exception {
    final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    final NodeGates gates = new NodeGates(NodeGatesTest.properties(), meters);
    final NodeGate m2 = gates.gate("m2max").orElseThrow();
    for (int i = 0; i < NodeGates.MAX_METERED_MODELS; i++) {
      gates.acquire(m2, "junk-" + i, Priority.INTERACTIVE).close();
    }
    gates.acquire(gates.gate("ultra64").orElseThrow(), "x", Priority.INTERACTIVE).close();
    assertEquals(1, meters.find("router.gate.active").tag("node", "ultra64").gauges().size());
  }

  @Test
  @DisplayName("the waiting and oldest-wait gauges show a request in line")
  void waitingGauges() throws Exception {
    final AtomicLong clock = new AtomicLong(1_000);
    final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    final NodeGates gates = new NodeGates(NodeGatesTest.properties(), meters, clock::get);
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
}
