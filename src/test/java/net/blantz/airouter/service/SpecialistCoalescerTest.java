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
package net.blantz.airouter.service;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Duplicate Claude Code specialist requests are answered once. */
@DisplayName("SpecialistCoalescer")
class SpecialistCoalescerTest {

  private final SpecialistCoalescer coalescer = new SpecialistCoalescer();
  private final AtomicLong now = new AtomicLong(1_000);
  private final AtomicInteger calls = new AtomicInteger();

  /** Starts the original on another thread, holding it until {@code release} counts down. */
  private CompletableFuture<String> original(
      final CountDownLatch started, final CountDownLatch release, final RuntimeException failure) {
    final CompletableFuture<String> result = new CompletableFuture<>();
    new Thread(
            () -> {
              try {
                result.complete(
                    coalescer.answer(
                        "s:plan",
                        () -> {
                          calls.incrementAndGet();
                          started.countDown();
                          await(release);
                          if (failure != null) throw failure;
                          return "The plan.";
                        }));
              } catch (RuntimeException e) {
                result.completeExceptionally(e);
              }
            })
        .start();
    return result;
  }

  /** Runs {@code call} on its own thread and returns once it is waiting on the original. */
  private static <T> CompletableFuture<T> waitingDuplicate(
      final java.util.function.Supplier<T> call) {
    final CompletableFuture<T> result = new CompletableFuture<>();
    final Thread thread =
        new Thread(
            () -> {
              try {
                result.complete(call.get());
              } catch (RuntimeException e) {
                result.completeExceptionally(e);
              }
            });
    thread.start();
    final long deadline = System.currentTimeMillis() + 10_000;
    while (thread.getState() != Thread.State.TIMED_WAITING
        && thread.isAlive()
        && System.currentTimeMillis() < deadline) {
      Thread.onSpinWait();
    }
    return result;
  }

  private static void await(final CountDownLatch latch) {
    try {
      latch.await(10, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  @Test
  @DisplayName("a duplicate waits for the original and gets the same answer; the route runs once")
  void duplicateSharesTheAnswer() throws Exception {
    final CountDownLatch started = new CountDownLatch(1);
    final CountDownLatch release = new CountDownLatch(1);
    final CompletableFuture<String> first = original(started, release, null);
    await(started);
    final CompletableFuture<String> second =
        waitingDuplicate(() -> coalescer.answer("s:plan", () -> "second run"));
    release.countDown();
    assertAll(
        () -> assertEquals("The plan.", first.get(10, TimeUnit.SECONDS)),
        () -> assertEquals("The plan.", second.get(10, TimeUnit.SECONDS)),
        () -> assertEquals(1, calls.get()));
  }

  @Test
  @DisplayName("a duplicate gets the original's failure")
  void duplicateSharesTheFailure() throws Exception {
    final CountDownLatch started = new CountDownLatch(1);
    final CountDownLatch release = new CountDownLatch(1);
    final IllegalStateException boom = new IllegalStateException("boom");
    final CompletableFuture<String> first = original(started, release, boom);
    await(started);
    final CompletableFuture<Throwable> second =
        waitingDuplicate(
            () ->
                assertThrows(RuntimeException.class, () -> coalescer.answer("s:plan", () -> "x")));
    release.countDown();
    assertSame(boom, second.get(10, TimeUnit.SECONDS));
    assertThrows(Exception.class, () -> first.get(10, TimeUnit.SECONDS));
  }

  @Test
  @DisplayName("a request after the original finished runs the route again")
  void sequentialRequestsRunTwice() {
    assertEquals("a", coalescer.answer("k", () -> "a"));
    assertEquals("b", coalescer.answer("k", () -> "b"));
  }

  @Test
  @DisplayName("an in-flight answer older than the window is not shared")
  void staleEntryNotShared() throws Exception {
    coalescer.useClock(now::get, 10_000);
    final CountDownLatch started = new CountDownLatch(1);
    final CountDownLatch release = new CountDownLatch(1);
    final CompletableFuture<String> first = original(started, release, null);
    await(started);
    now.addAndGet(SpecialistCoalescer.WINDOW_MS + 1);
    assertEquals("fresh", coalescer.answer("s:plan", () -> "fresh"));
    release.countDown();
    assertEquals("The plan.", first.get(10, TimeUnit.SECONDS));
  }

  @Test
  @DisplayName("an in-flight answer exactly the window old is still shared with a duplicate")
  void anAnswerExactlyTheWindowOldIsStillShared() throws Exception {
    coalescer.useClock(now::get, 50);
    final CountDownLatch started = new CountDownLatch(1);
    final CountDownLatch release = new CountDownLatch(1);
    final CompletableFuture<String> first = original(started, release, null);
    await(started);
    now.addAndGet(SpecialistCoalescer.WINDOW_MS);
    // The duplicate waits for the held original (and so runs out of time) rather than answering
    // on its own.
    final IllegalStateException e =
        assertThrows(IllegalStateException.class, () -> coalescer.answer("s:plan", () -> "fresh"));
    assertTrue(e.getMessage().contains("Timed out"));
    release.countDown();
    assertEquals("The plan.", first.get(10, TimeUnit.SECONDS));
  }

  @Test
  @DisplayName("a duplicate that waits too long fails")
  void duplicateTimesOut() throws Exception {
    coalescer.useClock(now::get, 50);
    final CountDownLatch started = new CountDownLatch(1);
    final CountDownLatch release = new CountDownLatch(1);
    final CompletableFuture<String> first = original(started, release, null);
    await(started);
    final IllegalStateException e =
        assertThrows(IllegalStateException.class, () -> coalescer.answer("s:plan", () -> "x"));
    assertTrue(e.getMessage().contains("Timed out"));
    release.countDown();
    first.get(10, TimeUnit.SECONDS);
  }

  @Test
  @DisplayName("an interrupted duplicate fails and keeps its interrupt flag")
  void duplicateInterrupted() throws Exception {
    final CountDownLatch started = new CountDownLatch(1);
    final CountDownLatch release = new CountDownLatch(1);
    final CompletableFuture<String> first = original(started, release, null);
    await(started);
    Thread.currentThread().interrupt();
    try {
      assertThrows(IllegalStateException.class, () -> coalescer.answer("s:plan", () -> "x"));
      assertTrue(Thread.interrupted());
    } finally {
      Thread.interrupted();
      release.countDown();
    }
    first.get(10, TimeUnit.SECONDS);
  }

  @Test
  @DisplayName("stream: the first request streams its pieces; a duplicate gets the whole answer")
  void streamFirstPiecesDuplicateWhole() throws Exception {
    final CountDownLatch started = new CountDownLatch(1);
    final CountDownLatch release = new CountDownLatch(1);
    final java.util.List<String> firstPieces = new java.util.concurrent.CopyOnWriteArrayList<>();
    final CompletableFuture<Void> first = new CompletableFuture<>();
    new Thread(
            () -> {
              coalescer.stream(
                  "s:code",
                  onText -> {
                    calls.incrementAndGet();
                    onText.accept("for");
                    started.countDown();
                    await(release);
                    onText.accept(" ;;");
                  },
                  firstPieces::add);
              first.complete(null);
            })
        .start();
    await(started);
    final java.util.List<String> secondPieces = new java.util.concurrent.CopyOnWriteArrayList<>();
    final CompletableFuture<Boolean> second =
        waitingDuplicate(
            () -> {
              coalescer.stream("s:code", onText -> onText.accept("second run"), secondPieces::add);
              return true;
            });
    release.countDown();
    first.get(10, TimeUnit.SECONDS);
    second.get(10, TimeUnit.SECONDS);
    assertAll(
        () -> assertEquals(java.util.List.of("for", " ;;"), firstPieces),
        () -> assertEquals(java.util.List.of("for ;;"), secondPieces),
        () -> assertEquals(1, calls.get()));
  }
}
