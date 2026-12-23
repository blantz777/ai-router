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

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Answers duplicate specialist requests once.
 *
 * <p>Claude Code routinely sends two parallel {@code /v1/messages} requests for one prompt. On a
 * specialist route both would call the same agent with the same session, appending each turn's user
 * and AI messages to the session memory twice — halving the effective context and producing
 * incoherent history. The first request for a (session, category) runs the route; a second one that
 * arrives while it runs (or within {@link #WINDOW_MS} of its start) waits for it and gets the same
 * answer — or the same failure. Keyed on session and category only: the two requests carry slightly
 * different histories and system reminders, so the prompt can't be part of the key.
 *
 * <p>Moved here from {@code AnthropicService} in frontend-protocols 3.0: whether two requests are
 * the same route, and the memory it protects, are the router's.
 */
@Component
public class SpecialistCoalescer {

  private static final Logger log = LoggerFactory.getLogger(SpecialistCoalescer.class);

  /** How long after it starts an in-flight answer is shared with a duplicate. */
  static final long WINDOW_MS = 3_000;

  /** How long a duplicate waits for the original's answer. */
  static final long WAIT_SECONDS = 300;

  private record InFlight(long startedAt, CompletableFuture<String> answer) {}

  private final Map<String, InFlight> inFlight = new ConcurrentHashMap<>();
  private LongSupplier clock = System::currentTimeMillis;
  private long waitMillis = TimeUnit.SECONDS.toMillis(WAIT_SECONDS);

  /** Creates the coalescer. */
  public SpecialistCoalescer() {}

  /** Replaces the millisecond clock and the duplicate's wait (for tests). */
  void useClock(final LongSupplier millis, final long waitForDuplicateMillis) {
    this.clock = millis;
    this.waitMillis = waitForDuplicateMillis;
  }

  /**
   * Streams the answer for {@code key}: the first request runs {@code route}, handing each piece to
   * {@code onText} as it is written; a duplicate that arrives while it runs waits for the whole
   * answer and gets it as one piece.
   *
   * @param key the session and category
   * @param route streams the answer to the consumer it is given
   * @param onText receives the answer, in pieces (first request) or whole (a duplicate)
   */
  public void stream(
      final String key, final Consumer<Consumer<String>> route, final Consumer<String> onText) {
    final boolean[] mine = {false};
    final String answer =
        answer(
            key,
            () -> {
              mine[0] = true;
              final StringBuilder whole = new StringBuilder();
              route.accept(
                  piece -> {
                    whole.append(piece);
                    onText.accept(piece);
                  });
              return whole.toString();
            });
    if (!mine[0]) onText.accept(answer);
  }

  /**
   * Returns the answer for {@code key}: runs {@code route} unless a duplicate of this request is
   * already running, in which case waits for that one's answer.
   *
   * @param key the session and category
   * @param route produces the answer
   * @return the answer
   */
  // Reference identity (winner == mine) is intentional: it tells whether THIS call's entry won the
  // atomic computeIfAbsent race; equals() would be semantically wrong here.
  @SuppressWarnings("PMD.CompareObjectsWithEquals")
  public String answer(final String key, final Supplier<String> route) {
    final long now = clock.getAsLong();
    inFlight.entrySet().removeIf(e -> now - e.getValue().startedAt() > WINDOW_MS);
    final InFlight mine = new InFlight(now, new CompletableFuture<>());
    final InFlight winner = inFlight.computeIfAbsent(key, k -> mine);
    if (winner == mine) {
      try {
        final String answer = route.get();
        mine.answer().complete(answer);
        return answer;
      } catch (RuntimeException e) {
        mine.answer().completeExceptionally(e);
        throw e;
      } finally {
        inFlight.remove(key, mine);
      }
    }
    log.info("Dispatch: duplicate request — waiting on the in-flight answer for {}", key);
    try {
      return winner.answer().get(waitMillis, TimeUnit.MILLISECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted waiting for the duplicate's answer", e);
    } catch (ExecutionException e) {
      // The original's own failure (only a RuntimeException completes the future exceptionally).
      throw (RuntimeException) e.getCause(); // NOPMD - PreserveStackTrace: the cause is the error
    } catch (TimeoutException e) {
      throw new IllegalStateException("Timed out waiting for the duplicate's answer", e);
    }
  }
}
