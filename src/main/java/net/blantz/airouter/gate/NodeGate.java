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

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The line in front of one Ollama node: at most {@code slotsPerModel} requests in flight per model
 * (and at most {@code maxInFlight} across the node's models, when set); the rest wait, ordered by
 * {@link Priority} and then arrival. A request that waits past {@code starvationAfter} counts as
 * interactive; one that waits past {@code maxWait} gets a {@link NodeBusyException}. The models are
 * independent: a free slot for one model is taken even while a higher-priority request waits for
 * another.
 *
 * <p>A caller holds its slot through a {@link Permit} until it closes it — for a streamed answer,
 * when the stream ends. An interrupted waiter leaves the line.
 *
 * <p>A model can also be {@linkplain #reserve reserved}: taken out of use while something else
 * needs its memory (Ai-router#41). The reservation waits in the same line until the model's
 * requests in flight are done, and until it is closed the model's requests wait.
 */
public final class NodeGate {

  private static final Logger log = LoggerFactory.getLogger(NodeGate.class);

  /** The model name used when a request names none. */
  static final String UNKNOWN_MODEL = "unknown";

  /** A held slot. Closing it frees the slot; closing it again does nothing. */
  public interface Permit extends AutoCloseable {
    @Override
    void close();
  }

  /** The permit for a call that no gate covers. */
  public static final Permit NONE = () -> {};

  /** Hears how each wait ended: {@code ran}, {@code timeout} or {@code cancelled}. */
  @FunctionalInterface
  public interface WaitListener {
    /**
     * Called once per {@link #acquire}.
     *
     * @param model the model
     * @param priority the request's priority
     * @param nanos how long it waited
     * @param outcome {@code ran}, {@code timeout} or {@code cancelled}
     */
    void waited(String model, Priority priority, long nanos, String outcome);
  }

  /**
   * A node's limits.
   *
   * @param slotsPerModel requests in flight per model (at least 1)
   * @param maxInFlight requests in flight across the node's models; 0 or less means no cap
   * @param maxWait the longest a request waits
   * @param starvationAfter a request waiting this long counts as interactive
   * @param maxHold a slot held this long is taken back
   */
  public record Settings(
      int slotsPerModel,
      int maxInFlight,
      Duration maxWait,
      Duration starvationAfter,
      Duration maxHold) {

    /** Clamps {@code slotsPerModel} to at least 1. */
    public Settings {
      slotsPerModel = Math.max(1, slotsPerModel);
    }
  }

  /**
   * One model's state.
   *
   * @param model the model
   * @param active requests in flight
   * @param waiting requests waiting, per priority
   * @param oldestWaitSeconds how long the longest-waiting request has waited, 0 when none waits
   * @param reserved whether the model is out of use now ({@link #reserve})
   */
  public record ModelState(
      String model,
      int active,
      Map<Priority, Integer> waiting,
      double oldestWaitSeconds,
      boolean reserved) {}

  /**
   * The node's state, for the dashboard.
   *
   * @param node the node id
   * @param slotsPerModel the slots per model
   * @param maxInFlight the node cap (0: none)
   * @param inFlight requests in flight across the node's models
   * @param models each model seen so far
   */
  public record Snapshot(
      String node, int slotsPerModel, int maxInFlight, int inFlight, List<ModelState> models) {}

  private final String node;
  private final Settings settings;
  private final LongSupplier clock;
  private final WaitListener listener;

  private final ReentrantLock lock = new ReentrantLock();
  private final Map<String, Integer> active = new TreeMap<>();

  /** How many reservations each model that is out of use has. */
  private final Map<String, Integer> reserved = new TreeMap<>();

  private final List<Waiter> waiters = new ArrayList<>();
  private final List<Lease> leases = new ArrayList<>();
  private int inFlight;
  private long seq;

  /**
   * Creates a gate.
   *
   * @param node the node id
   * @param settings its limits
   * @param clock nanosecond time ({@code System::nanoTime}; a fake in tests)
   * @param listener hears each wait's outcome
   */
  public NodeGate(
      final String node,
      final Settings settings,
      final LongSupplier clock,
      final WaitListener listener) {
    this.node = node;
    this.settings = settings;
    this.clock = clock;
    this.listener = listener;
  }

  /**
   * The node id.
   *
   * @return e.g. {@code ultra64}
   */
  public String node() {
    return node;
  }

  /**
   * The gate's limits.
   *
   * @return the settings
   */
  public Settings settings() {
    return settings;
  }

  /**
   * The model name a gate keys on: Ollama's own default tag {@code :latest} added when a name has
   * no tag, {@code unknown} for none.
   *
   * @param model a model name, or {@code null}
   * @return the key
   */
  public static String modelKey(final @Nullable String model) {
    if (model == null || model.isBlank()) return UNKNOWN_MODEL;
    final String m = model.strip();
    return m.indexOf(':') < 0 ? m + ":latest" : m;
  }

  /**
   * Waits for a slot for {@code model} and takes it.
   *
   * @param model the model the request is for
   * @param priority the request's priority
   * @return the held slot; close it when the call (and its stream) is done
   * @throws NodeBusyException when no slot came free within {@code maxWait}
   * @throws InterruptedException when the waiting thread is interrupted (it leaves the line)
   */
  public Permit acquire(final @Nullable String model, final Priority priority)
      throws InterruptedException {
    return enter(model, priority, false);
  }

  /**
   * Takes a model out of use: waits in the line, at {@code priority}, until none of its requests is
   * in flight, and from then until the permit is closed the model's requests wait in the line (and
   * give up after {@code maxWait}, like any other). A request behind a waiting reservation in the
   * line doesn't pass it; one that ranks above it goes first. A model can be reserved more than
   * once at a time; it is back in use when every reservation is closed. A reservation is no
   * request: it takes no slot and is not taken back after {@code maxHold}.
   *
   * @param model the model
   * @param priority where in the line the reservation waits
   * @return the reservation; close it to put the model back in use
   * @throws NodeBusyException when the model's requests weren't done within {@code maxWait}
   * @throws InterruptedException when the waiting thread is interrupted (it leaves the line)
   */
  public Permit reserve(final @Nullable String model, final Priority priority)
      throws InterruptedException {
    return enter(model, priority, true);
  }

  private Permit enter(final @Nullable String model, final Priority priority, final boolean whole)
      throws InterruptedException {
    final String key = modelKey(model);
    lock.lock();
    try {
      active.putIfAbsent(key, 0);
      final long start = clock.getAsLong();
      final Waiter waiter = new Waiter(key, priority, seq++, start, lock.newCondition(), whole);
      waiters.add(waiter);
      admit();
      long remaining = settings.maxWait().toNanos();
      while (waiter.lease == null) {
        if (remaining <= 0) {
          waiters.remove(waiter);
          prune(key);
          final long waited = clock.getAsLong() - start;
          listener.waited(key, priority, waited, "timeout");
          log.warn(
              "NodeGate {}: {} ({}) gave up after {} s",
              node,
              key,
              priority.tag(),
              Duration.ofNanos(waited).toSeconds());
          throw new NodeBusyException(node, key, waiting(key), Duration.ofNanos(waited));
        }
        try {
          remaining = waiter.ready.awaitNanos(remaining);
        } catch (InterruptedException e) {
          if (waiter.lease == null) {
            waiters.remove(waiter);
            prune(key);
          } else {
            waiter.lease.close();
          }
          listener.waited(key, priority, clock.getAsLong() - start, "cancelled");
          throw e;
        }
      }
      listener.waited(key, priority, clock.getAsLong() - start, "ran");
      return waiter.lease;
    } finally {
      lock.unlock();
    }
  }

  /**
   * Requests in flight for a model.
   *
   * @param model the model
   * @return the count
   */
  public int active(final String model) {
    lock.lock();
    try {
      return active.getOrDefault(modelKey(model), 0);
    } finally {
      lock.unlock();
    }
  }

  /**
   * Requests in flight across the node's models.
   *
   * @return the count
   */
  public int inFlight() {
    lock.lock();
    try {
      return inFlight;
    } finally {
      lock.unlock();
    }
  }

  /**
   * Requests waiting for a model at a priority.
   *
   * @param model the model
   * @param priority the priority they arrived with
   * @return the count
   */
  public int waiting(final String model, final Priority priority) {
    final String key = modelKey(model);
    lock.lock();
    try {
      return (int)
          waiters.stream().filter(w -> w.model.equals(key) && w.priority == priority).count();
    } finally {
      lock.unlock();
    }
  }

  /**
   * Requests waiting for a model, at any priority.
   *
   * @param model the model
   * @return the count
   */
  public int queued(final String model) {
    final String key = modelKey(model);
    lock.lock();
    try {
      return waiting(key);
    } finally {
      lock.unlock();
    }
  }

  /**
   * Whether a model is out of use now.
   *
   * @param model the model
   * @return true while a {@link #reserve reservation} on it is open
   */
  public boolean reserved(final String model) {
    final String key = modelKey(model);
    lock.lock();
    try {
      return reserved.containsKey(key);
    } finally {
      lock.unlock();
    }
  }

  /**
   * How long the longest-waiting request for a model has waited.
   *
   * @param model the model
   * @return seconds, 0 when none waits
   */
  public double oldestWaitSeconds(final String model) {
    final String key = modelKey(model);
    lock.lock();
    try {
      return oldestWait(key, clock.getAsLong());
    } finally {
      lock.unlock();
    }
  }

  /**
   * The node's state.
   *
   * @return slots, in-flight count and each model's line
   */
  public Snapshot snapshot() {
    lock.lock();
    try {
      final long now = clock.getAsLong();
      final List<ModelState> models = new ArrayList<>();
      for (final Map.Entry<String, Integer> e : active.entrySet()) {
        final Map<Priority, Integer> line = new EnumMap<>(Priority.class);
        for (final Priority p : Priority.values()) line.put(p, 0);
        for (final Waiter w : waiters) {
          if (!w.whole && w.model.equals(e.getKey())) line.merge(w.priority, 1, Integer::sum);
        }
        models.add(
            new ModelState(
                e.getKey(),
                e.getValue(),
                line,
                oldestWait(e.getKey(), now),
                reserved.containsKey(e.getKey())));
      }
      return new Snapshot(
          node, settings.slotsPerModel(), settings.maxInFlight(), inFlight, List.copyOf(models));
    } finally {
      lock.unlock();
    }
  }

  // Requests waiting for a model, any priority (a waiting reservation is no request). Lock held.
  private int waiting(final String key) {
    return (int) waiters.stream().filter(w -> !w.whole && w.model.equals(key)).count();
  }

  // Lock held.
  private double oldestWait(final String key, final long now) {
    long oldest = 0;
    for (final Waiter w : waiters) {
      if (w.model.equals(key)) oldest = Math.max(oldest, now - w.enqueued);
    }
    return oldest / 1e9;
  }

  // Hands free slots to waiters, best first. Lock held.
  private void admit() {
    final long now = clock.getAsLong();
    reclaimExpired(now);
    final List<Waiter> order = new ArrayList<>(waiters);
    order.sort(Comparator.comparingInt((Waiter w) -> rank(w, now)).thenComparingLong(w -> w.seq));
    // Models with a reservation waiting ahead: their later requests don't pass it.
    final Set<String> closing = new HashSet<>();
    for (final Waiter w : order) {
      if (w.whole) {
        if (active.getOrDefault(w.model, 0) == 0) {
          waiters.remove(w);
          reserved.merge(w.model, 1, Integer::sum);
          w.lease = new Reservation(w.model);
          w.ready.signal();
        } else {
          closing.add(w.model);
        }
        continue;
      }
      if (reserved.containsKey(w.model) || closing.contains(w.model)) continue;
      // A full node admits no request, but a reservation further down may still be granted.
      if (settings.maxInFlight() > 0 && inFlight >= settings.maxInFlight()) continue;
      if (active.getOrDefault(w.model, 0) < settings.slotsPerModel()) {
        waiters.remove(w);
        active.merge(w.model, 1, Integer::sum);
        inFlight++;
        final Lease lease = new Lease(w.model, now);
        w.lease = lease;
        leases.add(lease);
        w.ready.signal();
      }
    }
  }

  private int rank(final Waiter w, final long now) {
    return now - w.enqueued >= settings.starvationAfter().toNanos() ? 0 : w.priority.ordinal();
  }

  // Takes back slots held past maxHold. Lock held.
  private void reclaimExpired(final long now) {
    final long maxHold = settings.maxHold().toNanos();
    for (final Lease lease : List.copyOf(leases)) {
      if (now - lease.acquired >= maxHold) {
        log.warn(
            "NodeGate {}: taking back a {} slot held for {} min",
            node,
            lease.model,
            Duration.ofNanos(now - lease.acquired).toMinutes());
        free(lease);
      }
    }
  }

  private void release(final Lease lease) {
    if (free(lease)) admit();
  }

  // Frees a lease's slot once; false when it was already free. Lock held.
  private boolean free(final Lease lease) {
    if (lease.released) return false;
    lease.released = true;
    leases.remove(lease);
    active.merge(lease.model, -1, Integer::sum);
    inFlight--;
    prune(lease.model);
    return true;
  }

  // Forgets a model with nothing in flight or waiting, so a client can't grow the map with model
  // names (Ai-router#22). Lock held.
  private void prune(final String key) {
    if (active.getOrDefault(key, 0) == 0
        && !reserved.containsKey(key)
        && waiters.stream().noneMatch(w -> w.model.equals(key))) {
      active.remove(key);
    }
  }

  /** A request in line. Its fields are guarded by the gate's lock. */
  private static final class Waiter {
    private final String model;
    private final Priority priority;
    final long seq; // package-private: read by the sort comparator
    private final long enqueued;
    private final Condition ready;

    /** Whether it waits for the whole model ({@link #reserve}), not for a slot. */
    private final boolean whole;

    private @Nullable Permit lease;

    Waiter(
        final String model,
        final Priority priority,
        final long seq,
        final long enqueued,
        final Condition ready,
        final boolean whole) {
      this.whole = whole;
      this.model = model;
      this.priority = priority;
      this.seq = seq;
      this.enqueued = enqueued;
      this.ready = ready;
    }
  }

  /** A model out of use. */
  private final class Reservation implements Permit {
    private final String model;
    private boolean closed;

    Reservation(final String model) {
      this.model = model;
    }

    @Override
    public void close() {
      lock.lock();
      try {
        if (closed) return;
        closed = true;
        reserved.computeIfPresent(model, (k, n) -> n > 1 ? n - 1 : null);
        prune(model);
        admit();
      } finally {
        lock.unlock();
      }
    }
  }

  /** A held slot. */
  private final class Lease implements Permit {
    private final String model;
    private final long acquired;
    private boolean released;

    Lease(final String model, final long acquired) {
      this.model = model;
      this.acquired = acquired;
    }

    @Override
    public void close() {
      lock.lock();
      try {
        release(this);
      } finally {
        lock.unlock();
      }
    }
  }
}
