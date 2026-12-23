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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** A model taken out of use at the gate (Ai-router#41). */
@DisplayName("NodeGate reservations")
class NodeGateReservationTest {

  private static final String A = "a:1";
  private static final String B = "b:1";
  private static final Duration LONG = Duration.ofMinutes(10);

  private final AtomicLong clock = new AtomicLong();
  private final List<String> order = Collections.synchronizedList(new ArrayList<>());

  private NodeGate gate(final int slots, final int cap, final Duration maxWait) {
    return new NodeGate(
        "n",
        new NodeGate.Settings(slots, cap, maxWait, LONG, Duration.ofHours(1)),
        clock::get,
        (model, priority, nanos, outcome) -> {});
  }

  private Thread request(final NodeGate gate, final String model, final String name) {
    return request(gate, model, name, Priority.INTERACTIVE);
  }

  private Thread request(
      final NodeGate gate, final String model, final String name, final Priority priority) {
    final Thread t =
        new Thread(
            () -> {
              try (NodeGate.Permit p = gate.acquire(model, priority)) {
                order.add(name);
              } catch (InterruptedException | NodeBusyException e) {
                order.add(name + ":" + e.getClass().getSimpleName());
              }
            });
    t.start();
    return t;
  }

  private Thread reservation(
      final NodeGate gate, final String model, final AtomicReference<NodeGate.Permit> into) {
    final Thread t =
        new Thread(
            () -> {
              try {
                into.set(gate.reserve(model, Priority.BACKGROUND));
                order.add("reserved");
              } catch (InterruptedException | NodeBusyException e) {
                order.add("reserve:" + e.getClass().getSimpleName());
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
  @DisplayName("a free model is reserved at once; its requests wait until the reservation closes")
  void reservedModelWaits() throws Exception {
    final NodeGate gate = gate(2, 0, LONG);
    final NodeGate.Permit out = gate.reserve(A, Priority.BACKGROUND);
    assertTrue(gate.reserved(A));
    assertFalse(gate.reserved(B));
    assertEquals(0, gate.inFlight(), "a reservation is no request");
    assertEquals(0, gate.active(A));

    final Thread waiting = request(gate, A, "a");
    await(() -> gate.queued(A) == 1);
    try (NodeGate.Permit other = gate.acquire(B, Priority.BACKGROUND)) {
      assertEquals(1, gate.active(B), "another model is not held up");
    }
    final NodeGate.Snapshot snap = gate.snapshot();
    assertEquals(1, snap.models().size());
    assertTrue(snap.models().get(0).reserved());
    assertEquals(1, snap.models().get(0).waiting().get(Priority.INTERACTIVE));
    assertEquals(List.of(), order);

    out.close();
    waiting.join(5000);
    assertEquals(List.of("a"), order);
    assertFalse(gate.reserved(A));
    out.close();
    assertFalse(gate.reserved(A), "closing twice does nothing");
    assertEquals(List.of(), gate.snapshot().models(), "nothing left of the model");
  }

  @Test
  @DisplayName("a reservation waits for the requests in flight; requests behind it don't pass it")
  void waitsForRequestsInFlight() throws Exception {
    final NodeGate gate = gate(2, 0, LONG);
    final NodeGate.Permit first = gate.acquire(A, Priority.INTERACTIVE);
    final AtomicReference<NodeGate.Permit> out = new AtomicReference<>();
    final Thread reserving = reservation(gate, A, out);
    await(() -> reserving.getState() == Thread.State.TIMED_WAITING);
    assertFalse(gate.reserved(A));
    assertEquals(0, gate.queued(A), "a waiting reservation is no request");
    assertEquals(0, gate.snapshot().models().get(0).waiting().get(Priority.BACKGROUND));

    // A slot is free, but this request is behind the reservation in the line: it waits.
    final Thread late = request(gate, A, "late", Priority.BACKGROUND);
    await(() -> gate.queued(A) == 1);
    assertEquals(1, gate.active(A));
    // One that ranks above the reservation goes first, as in any line.
    final Thread urgent = request(gate, A, "urgent");
    urgent.join(5000);
    assertEquals(List.of("urgent"), order);
    order.clear();

    first.close();
    reserving.join(5000);
    assertEquals(List.of("reserved"), order);
    assertTrue(gate.reserved(A));
    assertTrue(gate.snapshot().models().get(0).reserved());
    out.get().close();
    late.join(5000);
    assertEquals(List.of("reserved", "late"), order);
  }

  @Test
  @DisplayName("two reservations share a model; it is back in use when both are closed")
  void sharedReservation() throws Exception {
    final NodeGate gate = gate(1, 0, LONG);
    final NodeGate.Permit song = gate.reserve(A, Priority.BACKGROUND);
    final NodeGate.Permit picture = gate.reserve(A, Priority.BACKGROUND);
    final Thread waiting = request(gate, A, "a");
    await(() -> gate.queued(A) == 1);
    song.close();
    assertTrue(gate.reserved(A));
    assertEquals(List.of(), order);
    picture.close();
    waiting.join(5000);
    assertEquals(List.of("a"), order);
  }

  @Test
  @DisplayName("closing one of two reservations twice leaves the other holding the model")
  void closingTwiceTakesBackOnlyItsOwn() throws Exception {
    final NodeGate gate = gate(1, 0, LONG);
    final NodeGate.Permit song = gate.reserve(A, Priority.BACKGROUND);
    final NodeGate.Permit picture = gate.reserve(A, Priority.BACKGROUND);
    song.close();
    song.close();
    assertTrue(gate.reserved(A), "the picture still holds it");
    picture.close();
    assertFalse(gate.reserved(A));
  }

  @Test
  @DisplayName("a closed reservation nobody was waiting on leaves nothing of the model behind")
  void closingTheLastReservationForgetsTheModel() throws Exception {
    final NodeGate gate = gate(1, 0, LONG);
    final NodeGate.Permit out = gate.reserve(A, Priority.BACKGROUND);
    assertEquals(1, gate.snapshot().models().size());
    out.close();
    assertEquals(List.of(), gate.snapshot().models());
  }

  @Test
  @DisplayName("a reservation that gives up counts the requests in line, not the reservations")
  void aReservationThatGivesUpCountsRequestsOnly() throws Exception {
    final NodeGate gate = gate(1, 0, Duration.ofMillis(800));
    final NodeGate.Permit held = gate.acquire(A, Priority.INTERACTIVE);
    final AtomicReference<NodeBusyException> busy = new AtomicReference<>();
    final Thread giving =
        new Thread(
            () -> {
              try {
                gate.reserve(A, Priority.BACKGROUND);
              } catch (NodeBusyException e) {
                busy.set(e);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
            });
    giving.start();
    await(() -> giving.getState() == Thread.State.TIMED_WAITING);
    // These start later, so they are still in line when the first gives up.
    Thread.sleep(300);
    final Thread otherReservation = reservation(gate, A, new AtomicReference<>());
    final Thread request = request(gate, A, "late", Priority.BACKGROUND);
    await(() -> gate.queued(A) == 1);
    // And a request waiting for another model is not in this model's line.
    final NodeGate.Permit heldB = gate.acquire(B, Priority.INTERACTIVE);
    final Thread requestForB = request(gate, B, "b", Priority.BACKGROUND);
    await(() -> gate.queued(B) == 1);
    giving.join(5000);
    assertEquals(
        1, busy.get().waiting(), "one request in line; neither the reservation nor B's request");
    held.close();
    heldB.close();
    otherReservation.join(5000);
    request.join(5000);
    requestForB.join(5000);
  }

  @Test
  @DisplayName("a full node admits no request, but still grants a reservation")
  void fullNode() throws Exception {
    final NodeGate gate = gate(1, 1, LONG);
    final NodeGate.Permit busy = gate.acquire(B, Priority.INTERACTIVE);
    final Thread waiting = request(gate, A, "a");
    await(() -> gate.queued(A) == 1);
    // The request for A is ahead in the line and can't run (the node is full); the reservation
    // behind it is for another model and is granted.
    final NodeGate.Permit out = gate.reserve("c:1", Priority.BACKGROUND);
    assertTrue(gate.reserved("c:1"));
    out.close();
    busy.close();
    waiting.join(5000);
    assertEquals(List.of("a"), order);
  }

  @Test
  @DisplayName("a reservation gives up after max-wait, and leaves the line when interrupted")
  void givesUp() throws Exception {
    final NodeGate gate = gate(1, 0, Duration.ZERO);
    final NodeGate.Permit busy = gate.acquire(A, Priority.INTERACTIVE);
    assertThrows(NodeBusyException.class, () -> gate.reserve(A, Priority.BACKGROUND));
    assertFalse(gate.reserved(A));
    busy.close();
    assertEquals(List.of(), gate.snapshot().models());

    final NodeGate patient = gate(1, 0, LONG);
    final NodeGate.Permit held = patient.acquire(A, Priority.INTERACTIVE);
    final AtomicReference<NodeGate.Permit> out = new AtomicReference<>();
    final Thread reserving = reservation(patient, A, out);
    await(() -> reserving.getState() == Thread.State.TIMED_WAITING);
    reserving.interrupt();
    reserving.join(5000);
    assertEquals(List.of("reserve:InterruptedException"), order);
    // Gone from the line: a request behind it runs as soon as the slot is free.
    held.close();
    try (NodeGate.Permit next = patient.acquire(A, Priority.BACKGROUND)) {
      assertEquals(1, patient.active(A));
    }
  }

  @Test
  @DisplayName("a request for a reserved model gives up after max-wait like any other")
  void requestGivesUp() throws Exception {
    final NodeGate gate = gate(1, 0, Duration.ZERO);
    final NodeGate.Permit out = gate.reserve(A, Priority.BACKGROUND);
    final NodeBusyException e =
        assertThrows(NodeBusyException.class, () -> gate.acquire(A, Priority.INTERACTIVE));
    assertTrue(e.getMessage().contains(A), e.getMessage());
    assertTrue(gate.reserved(A));
    assertEquals(1, gate.snapshot().models().size(), "a reserved model stays listed");
    out.close();
  }

  @Test
  @DisplayName("a reservation is not taken back after max-hold")
  void notTakenBack() throws Exception {
    final NodeGate gate = gate(1, 0, Duration.ZERO);
    final NodeGate.Permit out = gate.reserve(A, Priority.BACKGROUND);
    clock.addAndGet(Duration.ofHours(2).toNanos());
    assertThrows(NodeBusyException.class, () -> gate.acquire(A, Priority.INTERACTIVE));
    assertTrue(gate.reserved(A));
    out.close();
  }
}
