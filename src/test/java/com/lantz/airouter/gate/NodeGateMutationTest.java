package com.lantz.airouter.gate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("NodeGate: the details")
class NodeGateMutationTest {

  private static final String A = "a:1";
  private static final String B = "b:1";
  private static final String C = "c:1";
  private static final Duration LONG = Duration.ofMinutes(10);

  /** Starts at a non-zero time so sums and differences of times differ. */
  private final AtomicLong clock = new AtomicLong(Duration.ofSeconds(10).toNanos());

  private final List<String> waits = Collections.synchronizedList(new ArrayList<>());

  private NodeGate gate(
      final int slots,
      final int cap,
      final Duration maxWait,
      final Duration starvation,
      final Duration maxHold) {
    return new NodeGate(
        "n",
        new NodeGate.Settings(slots, cap, maxWait, starvation, maxHold),
        clock::get,
        (model, priority, nanos, outcome) -> waits.add(model + "/" + outcome + "/" + nanos));
  }

  private NodeGate gate(final int slots, final int cap, final Duration maxWait) {
    return gate(slots, cap, maxWait, LONG, Duration.ofHours(1));
  }

  private static Thread waiter(
      final NodeGate gate,
      final String model,
      final Priority priority,
      final String name,
      final List<String> order) {
    final Thread t =
        new Thread(
            () -> {
              try (NodeGate.Permit p = gate.acquire(model, priority)) {
                order.add(name);
              } catch (InterruptedException e) {
                order.add(name + ":interrupted");
              }
            });
    t.start();
    return t;
  }

  private static void await(final BooleanSupplier condition) throws InterruptedException {
    final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() > deadline) throw new AssertionError("timed out");
      Thread.sleep(5);
    }
  }

  private List<String> models(final NodeGate gate) {
    return gate.snapshot().models().stream().map(NodeGate.ModelState::model).toList();
  }

  @Test
  @DisplayName("a name that starts with its tag separator keeps it")
  void modelKeyLeadingColon() {
    assertEquals(":tag", NodeGate.modelKey(":tag"));
  }

  @Test
  @DisplayName("NodeBusyException carries the line's length")
  void busyWaiting() {
    assertEquals(3, new NodeBusyException("n", "m", 3, Duration.ofSeconds(2)).waiting());
  }

  @Test
  @DisplayName("a wait that ran at once waited 0 ns, whatever the clock reads")
  void ranWaitedZero() throws Exception {
    final NodeGate gate = gate(1, 0, LONG);
    gate.acquire(A, Priority.INTERACTIVE).close();
    assertEquals(List.of(A + "/ran/0"), waits);
  }

  @Test
  @DisplayName("a timed-out request reports how long it waited and leaves no model behind")
  void timeoutAtTheNodeCap() throws Exception {
    final NodeGate gate = gate(1, 1, Duration.ZERO);
    try (NodeGate.Permit held = gate.acquire(A, Priority.INTERACTIVE)) {
      final NodeBusyException e =
          assertThrows(NodeBusyException.class, () -> gate.acquire(B, Priority.BACKGROUND));
      assertTrue(e.getMessage().contains("after 0 s"), e.getMessage());
      assertEquals(List.of(A), models(gate));
    }
    assertTrue(waits.contains(B + "/timeout/0"), waits.toString());
  }

  @Test
  @DisplayName("an interrupted waiter reports how long it waited and leaves no model behind")
  void interruptedAtTheNodeCap() throws Exception {
    final NodeGate gate = gate(1, 1, LONG);
    try (NodeGate.Permit held = gate.acquire(A, Priority.INTERACTIVE)) {
      final List<String> order = Collections.synchronizedList(new ArrayList<>());
      final Thread t = waiter(gate, B, Priority.BACKGROUND, "w", order);
      await(() -> gate.waiting(B, Priority.BACKGROUND) == 1);
      t.interrupt();
      t.join(5000);
      assertEquals(List.of("w:interrupted"), order);
      assertEquals(List.of(A), models(gate));
    }
    assertTrue(waits.contains(B + "/cancelled/0"), waits.toString());
  }

  @Test
  @DisplayName("closing a permit again does not reclaim other expired slots")
  void secondCloseDoesNotAdmit() throws Exception {
    final NodeGate gate = gate(1, 0, LONG, LONG, Duration.ofSeconds(1));
    final NodeGate.Permit a = gate.acquire(A, Priority.INTERACTIVE);
    gate.acquire(B, Priority.INTERACTIVE);
    a.close();
    clock.addAndGet(Duration.ofSeconds(2).toNanos());
    a.close();
    assertEquals(1, gate.active(B), "only an admission pass takes back B's slot");
  }

  @Test
  @DisplayName("inFlight releases the lock")
  void inFlightUnlocks() throws Exception {
    final NodeGate gate = gate(1, 0, LONG);
    assertEquals(0, gate.inFlight());
    assertEquals(0, CompletableFuture.supplyAsync(() -> gate.active(A)).get(5, TimeUnit.SECONDS));
  }

  @Test
  @DisplayName("waiting counts only the named model; the snapshot too")
  void waitingPerModel() throws Exception {
    final NodeGate gate = gate(1, 0, LONG);
    final NodeGate.Permit held = gate.acquire(A, Priority.INTERACTIVE);
    final NodeGate.Permit heldB = gate.acquire(B, Priority.INTERACTIVE);
    final List<String> order = Collections.synchronizedList(new ArrayList<>());
    final Thread t = waiter(gate, A, Priority.BACKGROUND, "w", order);
    await(() -> gate.waiting(A, Priority.BACKGROUND) == 1);
    assertEquals(0, gate.waiting(B, Priority.BACKGROUND));
    final NodeGate.ModelState b = gate.snapshot().models().get(1);
    assertEquals(B, b.model());
    assertEquals(0, b.waiting().get(Priority.BACKGROUND));
    // A model used and freed is forgotten even while another model has a line.
    gate.acquire(C, Priority.INTERACTIVE).close();
    assertEquals(List.of(A, B), models(gate));
    clock.addAndGet(Duration.ofSeconds(4).toNanos());
    assertEquals(4.0, gate.oldestWaitSeconds(A), 0.001);
    held.close();
    heldB.close();
    t.join(5000);
    assertEquals(List.of("w"), order);
  }

  @Test
  @DisplayName("priority holds until a request has waited starvation-after, then it is first")
  void starvationBoundary() throws Exception {
    final NodeGate gate = gate(1, 0, LONG, Duration.ofSeconds(5), Duration.ofHours(1));
    NodeGate.Permit held = gate.acquire(A, Priority.INTERACTIVE);
    final List<String> order = Collections.synchronizedList(new ArrayList<>());
    final Thread bg = waiter(gate, A, Priority.BACKGROUND, "background", order);
    await(() -> gate.waiting(A, Priority.BACKGROUND) == 1);
    final Thread chat = waiter(gate, A, Priority.INTERACTIVE, "interactive", order);
    await(() -> gate.waiting(A, Priority.INTERACTIVE) == 1);
    held.close();
    bg.join(5000);
    chat.join(5000);
    assertEquals(List.of("interactive", "background"), order);

    order.clear();
    held = gate.acquire(A, Priority.INTERACTIVE);
    final Thread old = waiter(gate, A, Priority.BACKGROUND, "old", order);
    await(() -> gate.waiting(A, Priority.BACKGROUND) == 1);
    clock.addAndGet(Duration.ofSeconds(5).toNanos());
    final Thread fresh = waiter(gate, A, Priority.INTERACTIVE, "fresh", order);
    await(() -> gate.waiting(A, Priority.INTERACTIVE) == 1);
    held.close();
    old.join(5000);
    fresh.join(5000);
    assertEquals(List.of("old", "fresh"), order);
  }

  @Test
  @DisplayName("a slot held exactly max-hold is taken back")
  void maxHoldBoundary() throws Exception {
    final NodeGate gate = gate(1, 0, LONG, LONG, Duration.ofSeconds(1));
    gate.acquire(A, Priority.INTERACTIVE);
    clock.addAndGet(Duration.ofSeconds(1).toNanos());
    try (NodeGate.Permit next = gate.acquire(A, Priority.INTERACTIVE)) {
      assertEquals(1, gate.active(A));
    }
    assertTrue(waits.stream().allMatch(w -> w.endsWith("/ran/0")), waits.toString());
  }
}
