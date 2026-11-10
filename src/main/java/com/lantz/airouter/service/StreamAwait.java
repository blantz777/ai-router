package com.lantz.airouter.service;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

/** Waiting for a streamed agent answer to finish. */
final class StreamAwait {

  private StreamAwait() {}

  /**
   * Waits for a streamed answer to finish, turning a failure into an {@code IllegalStateException}
   * (an interrupt keeps the thread's interrupt flag).
   *
   * @param done completes when the stream does
   * @param label names the answer in the exception message
   */
  static void await(final CompletableFuture<Void> done, final String label) {
    try {
      done.get();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted while streaming the " + label + " answer", e);
    } catch (ExecutionException e) {
      throw new IllegalStateException(label + " answer failed: " + e.getCause().getMessage(), e);
    }
  }
}
