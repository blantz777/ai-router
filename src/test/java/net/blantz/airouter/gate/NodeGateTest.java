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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.AbstractQueuedSynchronizer;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("NodeGate")
class NodeGateTest {

  private static final String A = "a:1";
  private static final String B = "b:1";
  private static final Duration LONG = Duration.ofMinutes(10);

  private static final String C = "c:1";

  /** Starts past zero, so a time and the difference between two times are never the same. */
  private final AtomicLong clock = new AtomicLong(Duration.ofSeconds(10).toNanos());

  private final List<String> outcomes = Collections.synchronizedList(new ArrayList<>());

  /** How long each wait took: {@code model/outcome/nanos}. */
  private final List<String> waits = Collections.synchronizedList(new ArrayList<>());

  private NodeGate gate(final int slots, final int cap, final Duration maxWait) {
    return gate(slots, cap, maxWait, LONG, Duration.ofHours(1));
  }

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
        (model, priority, nanos, outcome) -> {
          outcomes.add(model + "/" + priority + "/" + outcome);
          waits.add(model + "/" + outcome + "/" + nanos);
        });
  }

  private static List<String> models(final NodeGate gate) {
    return gate.snapshot().models().stream().map(NodeGate.ModelState::model).toList();
  }

  /** Starts a thread that waits for a slot, records its name when admitted and frees the slot. */
  private Thread waiter(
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

  @Test
  @DisplayName("model keys: :latest added, blank is unknown")
  void modelKey() {
    assertEquals("unknown", NodeGate.modelKey(null));
    assertEquals("unknown", NodeGate.modelKey("  "));
    assertEquals("qwen3-coder:latest", NodeGate.modelKey(" qwen3-coder "));
    assertEquals("qwen3.5:4b", NodeGate.modelKey("qwen3.5:4b"));
    assertEquals(":tag", NodeGate.modelKey(":tag"), "a name that is only a tag is left alone");
  }

  @Test
  @DisplayName("slots per model are at least 1")
  void slotsClamped() {
    assertEquals(1, new NodeGate.Settings(0, 0, LONG, LONG, LONG).slotsPerModel());
  }

  @Test
  @DisplayName("a request admitted at once waited no time, whatever the clock reads")
  void aRequestAdmittedAtOnceWaitedNoTime() throws Exception {
    final NodeGate gate = gate(1, 0, LONG);
    gate.acquire(A, Priority.INTERACTIVE).close();
    assertEquals(List.of(A + "/ran/0"), waits);
  }

  @Test
  @DisplayName("a model takes at most its slots; the next waits until one frees")
  void slotCount() throws Exception {
    final NodeGate gate = gate(2, 0, LONG);
    final NodeGate.Permit first = gate.acquire(A, Priority.INTERACTIVE);
    final NodeGate.Permit second = gate.acquire(A, Priority.INTERACTIVE);
    assertEquals(2, gate.active(A));
    final List<String> order = Collections.synchronizedList(new ArrayList<>());
    final Thread third = waiter(gate, A, Priority.INTERACTIVE, "third", order);
    await(() -> gate.waiting(A, Priority.INTERACTIVE) == 1);
    assertTrue(order.isEmpty());
    first.close();
    third.join(5000);
    assertEquals(List.of("third"), order);
    second.close();
    assertEquals(0, gate.active(A));
    assertEquals(0, gate.inFlight());
    assertEquals("n", gate.node());
  }

  @Test
  @DisplayName("two models on one node run side by side")
  void modelsIndependent() throws Exception {
    final NodeGate gate = gate(1, 0, LONG);
    try (NodeGate.Permit a = gate.acquire(A, Priority.BACKGROUND);
        NodeGate.Permit b = gate.acquire(B, Priority.BACKGROUND)) {
      assertEquals(2, gate.inFlight());
    }
    assertEquals(0, gate.inFlight());
  }

  @Test
  @DisplayName("a free model's request goes ahead of a higher priority waiting for a full one")
  void noHeadOfLineBlocking() throws Exception {
    final NodeGate gate = gate(1, 0, LONG);
    final NodeGate.Permit a = gate.acquire(A, Priority.INTERACTIVE);
    final List<String> order = Collections.synchronizedList(new ArrayList<>());
    final Thread waitingForA = waiter(gate, A, Priority.INTERACTIVE, "a", order);
    await(() -> gate.waiting(A, Priority.INTERACTIVE) == 1);
    try (NodeGate.Permit b = gate.acquire(B, Priority.BACKGROUND)) {
      assertEquals(1, gate.active(B));
    }
    a.close();
    waitingForA.join(5000);
    assertEquals(List.of("a"), order);
  }

  @Test
  @DisplayName("the node cap limits requests across models")
  void nodeCap() throws Exception {
    final NodeGate gate = gate(2, 1, LONG);
    final NodeGate.Permit a = gate.acquire(A, Priority.INTERACTIVE);
    final List<String> order = Collections.synchronizedList(new ArrayList<>());
    final Thread b = waiter(gate, B, Priority.INTERACTIVE, "b", order);
    await(() -> gate.waiting(B, Priority.INTERACTIVE) == 1);
    assertTrue(order.isEmpty());
    a.close();
    b.join(5000);
    assertEquals(List.of("b"), order);
  }

  @Test
  @DisplayName("interactive, then vision, then background")
  void priorityOrder() throws Exception {
    final NodeGate gate = gate(1, 0, LONG);
    final NodeGate.Permit held = gate.acquire(A, Priority.INTERACTIVE);
    final List<String> order = Collections.synchronizedList(new ArrayList<>());
    final Thread bg = waiter(gate, A, Priority.BACKGROUND, "background", order);
    await(() -> gate.waiting(A, Priority.BACKGROUND) == 1);
    final Thread vision = waiter(gate, A, Priority.VISION, "vision", order);
    await(() -> gate.waiting(A, Priority.VISION) == 1);
    final Thread chat = waiter(gate, A, Priority.INTERACTIVE, "interactive", order);
    await(() -> gate.waiting(A, Priority.INTERACTIVE) == 1);
    held.close();
    for (final Thread t : List.of(bg, vision, chat)) t.join(5000);
    assertEquals(List.of("interactive", "vision", "background"), order);
  }

  @Test
  @DisplayName("first come, first served within a priority")
  void fifoWithinPriority() throws Exception {
    final NodeGate gate = gate(1, 0, LONG);
    final NodeGate.Permit held = gate.acquire(A, Priority.INTERACTIVE);
    final List<String> order = Collections.synchronizedList(new ArrayList<>());
    final Thread first = waiter(gate, A, Priority.BACKGROUND, "first", order);
    await(() -> gate.waiting(A, Priority.BACKGROUND) == 1);
    final Thread second = waiter(gate, A, Priority.BACKGROUND, "second", order);
    await(() -> gate.waiting(A, Priority.BACKGROUND) == 2);
    held.close();
    first.join(5000);
    second.join(5000);
    assertEquals(List.of("first", "second"), order);
  }

  @Test
  @DisplayName("past max wait: NodeBusyException with the line's length")
  void maxWait() throws Exception {
    final NodeGate gate = gate(1, 0, Duration.ofMillis(50));
    try (NodeGate.Permit held = gate.acquire(A, Priority.INTERACTIVE)) {
      final NodeBusyException e =
          assertThrows(NodeBusyException.class, () -> gate.acquire(A, Priority.BACKGROUND));
      assertEquals("n", e.node());
      assertEquals(A, e.model());
      assertEquals(0, e.waiting());
      assertTrue(e.getMessage().startsWith("Node busy: n (a:1)"), e.getMessage());
      assertEquals(0, gate.waiting(A, Priority.BACKGROUND));
    }
    assertTrue(outcomes.contains(A + "/BACKGROUND/timeout"), outcomes.toString());
    assertTrue(outcomes.contains(A + "/INTERACTIVE/ran"), outcomes.toString());
  }

  @Test
  @DisplayName("the busy answer says how many requests were still waiting")
  void theBusyAnswerCarriesTheLinesLength() {
    assertEquals(3, new NodeBusyException("n", "m", 3, Duration.ofSeconds(2)).waiting());
  }

  @Test
  @DisplayName("a request that gives up at the node cap says how long it waited; its model is gone")
  void givingUpAtTheNodeCapLeavesNoModelBehind() throws Exception {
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
  @DisplayName("priority holds until a request has waited starvation-after; from then it is first")
  void starvationPromotion() throws Exception {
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

    // Exactly starvation-after is long enough.
    order.clear();
    held = gate.acquire(A, Priority.INTERACTIVE);
    final Thread old = waiter(gate, A, Priority.BACKGROUND, "old background", order);
    await(() -> gate.waiting(A, Priority.BACKGROUND) == 1);
    clock.addAndGet(Duration.ofSeconds(5).toNanos());
    assertEquals(5.0, gate.oldestWaitSeconds(A), 0.001);
    final Thread fresh = waiter(gate, A, Priority.INTERACTIVE, "new interactive", order);
    await(() -> gate.waiting(A, Priority.INTERACTIVE) == 1);
    held.close();
    old.join(5000);
    fresh.join(5000);
    assertEquals(List.of("old background", "new interactive"), order);
  }

  @Test
  @DisplayName("an interrupted waiter leaves the line")
  void cancelledWaiter() throws Exception {
    final NodeGate gate = gate(1, 0, LONG);
    try (NodeGate.Permit held = gate.acquire(A, Priority.INTERACTIVE)) {
      final List<String> order = Collections.synchronizedList(new ArrayList<>());
      final Thread t = waiter(gate, A, Priority.BACKGROUND, "w", order);
      await(() -> gate.waiting(A, Priority.BACKGROUND) == 1);
      t.interrupt();
      t.join(5000);
      assertEquals(List.of("w:interrupted"), order);
      assertEquals(0, gate.waiting(A, Priority.BACKGROUND));
    }
    assertEquals(0, gate.active(A));
    assertTrue(outcomes.contains(A + "/BACKGROUND/cancelled"), outcomes.toString());
  }

  @Test
  @DisplayName("a waiter interrupted at the node cap says how long it waited; its model is gone")
  void interruptedAtTheNodeCapLeavesNoModelBehind() throws Exception {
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
  @DisplayName("a waiter interrupted as its slot came free gives the slot back")
  void interruptedAfterAdmission() throws Exception {
    final AtomicReference<Thread> victim = new AtomicReference<>();
    final AtomicBoolean interruptOnTick = new AtomicBoolean();
    final NodeGate gate =
        new NodeGate(
            "n",
            new NodeGate.Settings(1, 0, LONG, LONG, Duration.ofHours(1)),
            () -> {
              // Called inside the gate's lock as the slot is handed over: interrupt the waiter
              // and wait until it has seen the interrupt and is parked on the lock (no longer on
              // its condition), so it is handed the slot and then throws InterruptedException.
              if (interruptOnTick.getAndSet(false)) {
                final Thread v = victim.get();
                v.interrupt();
                final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (!(LockSupport.getBlocker(v) instanceof AbstractQueuedSynchronizer)
                    && System.nanoTime() < deadline) {
                  Thread.onSpinWait();
                }
              }
              return 0L;
            },
            (model, priority, nanos, outcome) -> outcomes.add(outcome));
    final NodeGate.Permit held = gate.acquire(A, Priority.INTERACTIVE);
    final List<String> order = Collections.synchronizedList(new ArrayList<>());
    final Thread t = waiter(gate, A, Priority.BACKGROUND, "w", order);
    victim.set(t);
    await(() -> gate.waiting(A, Priority.BACKGROUND) == 1);
    interruptOnTick.set(true);
    held.close();
    t.join(5000);
    assertEquals(List.of("w:interrupted"), order);
    assertEquals(0, gate.active(A));
    assertTrue(outcomes.contains("cancelled"), outcomes.toString());
  }

  @Test
  @DisplayName("closing a permit twice frees one slot")
  void idempotentClose() throws Exception {
    final NodeGate gate = gate(1, 0, LONG);
    final NodeGate.Permit p = gate.acquire(A, Priority.INTERACTIVE);
    p.close();
    p.close();
    assertEquals(0, gate.active(A));
    assertEquals(0, gate.inFlight());
  }

  @Test
  @DisplayName("closing a permit again starts no new pass over the line")
  void aSecondCloseTakesNothingBack() throws Exception {
    final NodeGate gate = gate(1, 0, LONG, LONG, Duration.ofSeconds(1));
    final NodeGate.Permit a = gate.acquire(A, Priority.INTERACTIVE);
    gate.acquire(B, Priority.INTERACTIVE);
    a.close();
    clock.addAndGet(Duration.ofSeconds(2).toNanos());
    a.close();
    assertEquals(1, gate.active(B), "B's overdue slot is taken back only when the line next moves");
  }

  @Test
  @DisplayName("reading the in-flight count leaves the gate free for other threads")
  void readingInFlightLeavesTheGateFree() throws Exception {
    final NodeGate gate = gate(1, 0, LONG);
    assertEquals(0, gate.inFlight());
    assertEquals(0, CompletableFuture.supplyAsync(() -> gate.active(A)).get(5, TimeUnit.SECONDS));
  }

  @Test
  @DisplayName("a slot held for max-hold is taken back, and the next request does not wait")
  void maxHold() throws Exception {
    final NodeGate gate = gate(1, 0, LONG, LONG, Duration.ofSeconds(1));
    final NodeGate.Permit forgotten = gate.acquire(A, Priority.INTERACTIVE);
    // Exactly max-hold is long enough.
    clock.addAndGet(Duration.ofSeconds(1).toNanos());
    try (NodeGate.Permit next = gate.acquire(A, Priority.INTERACTIVE)) {
      assertEquals(1, gate.active(A));
      forgotten.close();
      assertEquals(1, gate.active(A));
    }
    assertEquals(0, gate.active(A));
    assertTrue(waits.stream().allMatch(w -> w.endsWith("/ran/0")), waits.toString());
  }

  @Test
  @DisplayName("the snapshot shows each model's slots and line")
  void snapshot() throws Exception {
    final NodeGate gate = gate(1, 3, LONG);
    final NodeGate.Permit held = gate.acquire(A, Priority.INTERACTIVE);
    final List<String> order = Collections.synchronizedList(new ArrayList<>());
    final Thread t = waiter(gate, A, Priority.VISION, "v", order);
    await(() -> gate.waiting(A, Priority.VISION) == 1);
    final NodeGate.Permit heldB = gate.acquire(B, Priority.BACKGROUND);
    // A's line is A's alone.
    assertEquals(0, gate.waiting(B, Priority.VISION));
    // A model used and freed is forgotten even while another model has a line.
    gate.acquire(C, Priority.INTERACTIVE).close();
    assertEquals(List.of(A, B), models(gate));
    clock.addAndGet(Duration.ofSeconds(3).toNanos());

    final NodeGate.Snapshot snap = gate.snapshot();
    assertEquals("n", snap.node());
    assertEquals(1, snap.slotsPerModel());
    assertEquals(3, snap.maxInFlight());
    assertEquals(2, snap.inFlight());
    assertEquals(2, snap.models().size());
    final NodeGate.ModelState a = snap.models().get(0);
    assertEquals(A, a.model());
    assertEquals(1, a.active());
    assertEquals(1, a.waiting().get(Priority.VISION));
    assertEquals(0, a.waiting().get(Priority.BACKGROUND));
    assertEquals(3.0, a.oldestWaitSeconds(), 0.001);
    final NodeGate.ModelState b = snap.models().get(1);
    assertEquals(B, b.model());
    assertEquals(1, b.active());
    assertEquals(0, b.waiting().get(Priority.VISION));
    assertEquals(0.0, b.oldestWaitSeconds(), 0.001);

    heldB.close();
    held.close();
    t.join(5000);
    assertEquals(List.of("v"), order);
  }

  @Test
  @DisplayName("the no-op permit closes quietly")
  void nonePermit() {
    NodeGate.NONE.close();
    assertSame(NodeGate.NONE, NodeGate.NONE);
  }

  @Test
  @DisplayName("a model with nothing in flight or waiting is forgotten (Ai-router#22)")
  void idleModelsAreForgotten() throws Exception {
    final NodeGate gate = gate(1, 0, Duration.ZERO);
    try (NodeGate.Permit p = gate.acquire(A, Priority.INTERACTIVE)) {
      assertEquals(1, gate.snapshot().models().size());
      // A request that gives up waiting leaves nothing behind either.
      assertThrows(NodeBusyException.class, () -> gate.acquire(A, Priority.BACKGROUND));
      assertEquals(1, gate.snapshot().models().size());
    }
    for (int i = 0; i < 50; i++) {
      gate.acquire("junk-" + i, Priority.INTERACTIVE).close();
    }
    assertTrue(gate.snapshot().models().isEmpty());
  }
}
