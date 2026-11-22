package com.lantz.airouter.service;

import dev.langchain4j.service.TokenStream;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

/** Waiting for a streamed agent answer to finish. */
final class StreamAwait {

  /**
   * The longest a streamed answer may take, waiting in a node's gate (up to 10 min) included,
   * before the request gives up instead of holding its thread forever (Ai-router#19).
   */
  static final java.time.Duration MAX_WAIT = java.time.Duration.ofMinutes(30);

  private StreamAwait() {}

  /**
   * Waits for a streamed answer to finish, turning a failure into an {@code IllegalStateException}
   * (an interrupt keeps the thread's interrupt flag).
   *
   * @param done completes when the stream does
   * @param label names the answer in the exception message
   */
  static void await(final CompletableFuture<Void> done, final String label) {
    await(done, label, MAX_WAIT);
  }

  /**
   * Waits at most {@code limit} for a streamed answer to finish.
   *
   * @param done completes when the stream does
   * @param label names the answer in the exception message
   * @param limit how long to wait
   */
  static void await(
      final CompletableFuture<Void> done, final String label, final java.time.Duration limit) {
    try {
      done.get(limit.toMillis(), TimeUnit.MILLISECONDS);
    } catch (TimeoutException e) {
      done.cancel(true);
      throw new IllegalStateException(
          "The " + label + " answer didn't finish within " + limit.toMinutes() + " min", e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted while streaming the " + label + " answer", e);
    } catch (ExecutionException e) {
      throw new IllegalStateException(label + " answer failed: " + e.getCause().getMessage(), e);
    }
  }

  /**
   * Starts a token stream, hands each piece to {@code onText} as it arrives and waits for the end.
   *
   * @param stream the agent's token stream (not started)
   * @param onText receives each piece, in order
   * @param label names the answer in a failure's message
   */
  static void forward(final TokenStream stream, final Consumer<String> onText, final String label) {
    final CompletableFuture<Void> done = new CompletableFuture<>();
    stream
        .onPartialResponse(onText)
        .onCompleteResponse(r -> done.complete(null))
        .onError(done::completeExceptionally)
        .start();
    await(done, label);
  }
}
