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

import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * One request's standalone search query from {@link SearchRewriter}, started only when something
 * needs it (the RAG probe or a retriever), so a request that never searches never calls the model.
 * Waiting for it is bounded: past the timeout, counted from the start, there is no rewrite and the
 * rules' search text is searched alone.
 */
public final class SearchRewrite {

  private static final Logger log = LoggerFactory.getLogger(SearchRewrite.class);

  /** No rewrite: no history, rewriting off, or a route that doesn't search. */
  public static final SearchRewrite NONE = new SearchRewrite(null, 0, System::currentTimeMillis);

  private final @Nullable Supplier<CompletableFuture<String>> starter;
  private final long timeoutMs;
  private final LongSupplier clock;
  private final Object lock = new Object();
  private @Nullable CompletableFuture<String> future;
  private long deadline;

  /**
   * Creates a rewrite that starts when first needed.
   *
   * @param starter starts the model call; its result is the accepted query or {@code null}
   * @param timeoutMs how long, from the start, a caller waits for it
   * @param clock milliseconds
   */
  SearchRewrite(
      final @Nullable Supplier<CompletableFuture<String>> starter,
      final long timeoutMs,
      final LongSupplier clock) {
    this.starter = starter;
    this.timeoutMs = timeoutMs;
    this.clock = clock;
  }

  /** Starts the model call, once; a no-op for {@link #NONE}. */
  public void begin() {
    synchronized (lock) {
      if (starter == null || future != null) return;
      future = starter.get();
      deadline = clock.getAsLong() + timeoutMs;
    }
  }

  /**
   * Returns the rewritten query, starting it if it hasn't started, waiting at most until the
   * timeout.
   *
   * @return the query, or {@code null}: none, rejected, failed or too slow
   */
  public @Nullable String query() {
    final CompletableFuture<String> started;
    final long waitMs;
    synchronized (lock) {
      begin();
      if (future == null) return null;
      started = future;
      waitMs = Math.max(0, deadline - clock.getAsLong());
    }
    try {
      return started.get(waitMs, TimeUnit.MILLISECONDS);
    } catch (TimeoutException e) {
      started.cancel(true);
      log.info("Rewrite: no answer within {} ms; searching the rules' text alone", timeoutMs);
      return null;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return null;
    } catch (ExecutionException | CancellationException e) {
      return null;
    }
  }
}
