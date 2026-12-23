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

import dev.langchain4j.model.chat.response.PartialResponse;
import dev.langchain4j.model.chat.response.PartialResponseContext;
import dev.langchain4j.model.chat.response.StreamingHandle;
import dev.langchain4j.service.TokenStream;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Waiting for a streamed agent answer to finish, and stopping it when the request gives up
 * (Ai-router#19): a request that times out, is interrupted (its client's keepalive failed) or whose
 * client is gone at the next piece cancels the model's stream through LangChain4j's {@link
 * StreamingHandle}, so Ollama stops generating and the node gate gets its slot back at once instead
 * of after an answer nobody reads.
 */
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
      throw new IllegalStateException(
          label + " answer failed: " + Objects.requireNonNull(e.getCause(), "a cause").getMessage(),
          e);
    }
  }

  /**
   * The stream's handle, once its first piece has come, and whether the request has given up.
   * Cancelling before the first piece takes effect at that piece.
   */
  static final class Cancel {
    private final AtomicReference<StreamingHandle> handle = new AtomicReference<>();
    private volatile boolean cancelled;

    /** Stops the stream now, or at its first piece if none has come yet. */
    void cancel() {
      cancelled = true;
      final StreamingHandle h = handle.get();
      if (h != null && !h.isCancelled()) h.cancel();
    }

    /**
     * A partial-response handler that remembers the stream's handle, passes each piece to {@code
     * onText}, and cancels the stream (and fails {@code done}) when {@code onText} throws (the
     * client is gone) or the request has already given up.
     *
     * @param onText receives each piece
     * @param done completes when the stream does
     * @return the handler for {@link TokenStream#onPartialResponseWithContext}
     */
    BiConsumer<PartialResponse, PartialResponseContext> pieces(
        final Consumer<String> onText, final CompletableFuture<Void> done) {
      return (partial, context) -> {
        handle.compareAndSet(null, context.streamingHandle());
        if (cancelled) {
          cancel();
          return;
        }
        try {
          onText.accept(partial.text());
        } catch (RuntimeException e) {
          cancel();
          done.completeExceptionally(e);
        }
      };
    }

    /**
     * Waits for the stream like {@link StreamAwait#await}, cancelling it if the wait fails.
     *
     * @param done completes when the stream does
     * @param label names the answer in the exception message
     */
    void await(final CompletableFuture<Void> done, final String label) {
      try {
        StreamAwait.await(done, label);
      } catch (RuntimeException e) {
        cancel();
        throw e;
      }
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
    final Cancel cancel = new Cancel();
    stream
        .onPartialResponseWithContext(cancel.pieces(onText, done))
        .onCompleteResponse(r -> done.complete(null))
        .onError(done::completeExceptionally)
        .start();
    cancel.await(done, label);
  }
}
