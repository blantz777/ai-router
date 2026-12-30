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
package net.blantz.airouter.registry;

import java.time.Duration;
import java.util.EnumMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Songs and pictures take turns on a machine too small to hold both servers' models: the 36 GB
 * Studio, where a song takes 23 GB and up to 38 GB at its end, a slide 21 GB and a cover more
 * (measured 2026-12-30, cluster-build#93). Songs run together, and so do pictures (each server
 * queues its own work), but never a song beside a picture: the one waits for the other kind's work
 * to end, and the first of a kind asks the other kind's server to give its memory back. So the art
 * server can keep its model between pictures and loses it only when a song begins.
 *
 * <p>A kind that waits is owed the next turn: work of the kind that has the machine, arriving
 * later, waits behind it. Off ({@code media.take-turns=false}) where the machine holds both.
 */
@Component
public class MediaTurns {

  /** What is made. */
  public enum Kind {
    /** A song, by the music server. */
    SONG,
    /** A picture, by the art server. */
    PICTURE
  }

  private final boolean on;
  private final Lock lock = new ReentrantLock();
  private final Condition turn = lock.newCondition();
  private final Map<Kind, Runnable> unloads = new EnumMap<>(Kind.class);
  private final Map<Kind, Integer> active = new EnumMap<>(Kind.class);
  private final Map<Kind, Integer> waiting = new EnumMap<>(Kind.class);
  private Optional<Kind> owed = Optional.empty();

  /**
   * Creates the turns.
   *
   * @param on whether songs and pictures take turns ({@code media.take-turns})
   */
  public MediaTurns(@Value("${media.take-turns:false}") final boolean on) {
    this.on = on;
  }

  /**
   * Says how a kind's server gives its memory back.
   *
   * @param kind what the server makes
   * @param unload asks the server for its memory; does nothing when it holds none
   */
  public void register(final Kind kind, final Runnable unload) {
    lock.lock();
    try {
      unloads.put(kind, unload);
    } finally {
      lock.unlock();
    }
  }

  /**
   * Work of a kind is about to start: waits until none of the other kind is in flight and, for the
   * first of its kind, has the other kind's server give its memory back.
   *
   * @param kind what is about to be made
   * @param patience how long to wait for the other kind's work
   * @return false when the other kind's work wasn't done in time: nothing began
   * @throws InterruptedException when interrupted while waiting
   */
  public boolean begin(final Kind kind, final Duration patience) throws InterruptedException {
    if (!on) return true;
    final Kind other = kind == Kind.SONG ? Kind.PICTURE : Kind.SONG;
    lock.lockInterruptibly();
    try {
      final boolean mine = awaitTurn(kind, other, patience);
      if (mine && active.merge(kind, 1, Integer::sum) == 1) {
        unloads.getOrDefault(other, () -> {}).run();
      }
      return mine;
    } finally {
      lock.unlock();
    }
  }

  /** Waits, holding the lock, while the other kind works or is owed the turn. */
  private boolean awaitTurn(final Kind kind, final Kind other, final Duration patience)
      throws InterruptedException {
    final long deadline = System.nanoTime() + patience.toNanos();
    waiting.merge(kind, 1, Integer::sum);
    try {
      boolean inTime = true;
      while (inTime && blocked(other)) {
        if (owed.isEmpty()) owed = Optional.of(kind);
        inTime = turn.await(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
      }
    } catch (InterruptedException e) {
      settle(kind);
      throw e;
    }
    settle(kind);
    return !blocked(other);
  }

  /** Whether the other kind has the machine, or is owed it. */
  private boolean blocked(final Kind other) {
    return active.getOrDefault(other, 0) > 0 || owed.equals(Optional.of(other));
  }

  /** One of a kind waits no more: the turn stays owed to its kind only while another waits. */
  private void settle(final Kind kind) {
    if (waiting.merge(kind, -1, Integer::sum) == 0 && owed.equals(Optional.of(kind))) {
      owed = Optional.empty();
    }
  }

  /**
   * Work of a kind is done, made or not.
   *
   * @param kind what was being made
   */
  public void end(final Kind kind) {
    lock.lock();
    try {
      // Nothing is counted while turns are off, so there is nothing to give back.
      active.computeIfPresent(kind, (k, n) -> n - 1);
      turn.signalAll();
    } finally {
      lock.unlock();
    }
  }
}
