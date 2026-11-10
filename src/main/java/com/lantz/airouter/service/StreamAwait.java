package com.lantz.airouter.service;

import dev.langchain4j.service.TokenStream;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.function.Consumer;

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
