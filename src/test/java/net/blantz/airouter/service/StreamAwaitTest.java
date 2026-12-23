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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("StreamAwait")
class StreamAwaitTest {

  @Test
  @DisplayName("a stream that never ends times out instead of holding the thread (Ai-router#19)")
  void timesOut() {
    final CompletableFuture<Void> never = new CompletableFuture<>();
    final IllegalStateException e =
        assertThrows(
            IllegalStateException.class,
            () -> StreamAwait.await(never, "planner", Duration.ofMillis(50)));
    assertTrue(e.getMessage().contains("planner answer didn't finish"));
    assertTrue(never.isCancelled());
  }

  @Test
  @DisplayName("a finished stream returns, a failed one throws")
  void finishedAndFailed() {
    assertDoesNotThrow(() -> StreamAwait.await(CompletableFuture.completedFuture(null), "x"));
    final IllegalStateException e =
        assertThrows(
            IllegalStateException.class,
            () ->
                StreamAwait.await(
                    CompletableFuture.failedFuture(new RuntimeException("boom")), "coder"));
    assertTrue(e.getMessage().contains("coder answer failed: boom"));
  }

  @Test
  @DisplayName("forward passes every piece on and returns when the stream completes")
  void forwards() {
    final StringBuilder seen = new StringBuilder();
    final net.blantz.airouter.TestTokenStream stream =
        (net.blantz.airouter.TestTokenStream) net.blantz.airouter.TestTokenStream.of("a", "b", "c");
    StreamAwait.forward(stream, seen::append, "coder");
    assertTrue("abc".contentEquals(seen));
    assertTrue(!stream.handle.isCancelled());
  }

  @Test
  @DisplayName("a client gone at a piece cancels the model's stream and fails (Ai-router#19)")
  void clientGoneCancelsTheStream() {
    final StringBuilder seen = new StringBuilder();
    final net.blantz.airouter.TestTokenStream stream =
        (net.blantz.airouter.TestTokenStream) net.blantz.airouter.TestTokenStream.of("a", "b", "c");
    final IllegalStateException e =
        assertThrows(
            IllegalStateException.class,
            () ->
                StreamAwait.forward(
                    stream,
                    text -> {
                      if ("b".equals(text)) throw new IllegalStateException("client gone");
                      seen.append(text);
                    },
                    "planner"));
    assertTrue(e.getMessage().contains("planner answer failed: client gone"));
    assertTrue(stream.handle.isCancelled(), "the stream was cancelled");
    assertTrue("a".contentEquals(seen), "no piece after the failure: " + seen);
  }

  @Test
  @DisplayName("giving up cancels the stream: at once with a handle, else at its first piece")
  void givingUpCancels() {
    final StreamAwait.Cancel early = new StreamAwait.Cancel();
    final CompletableFuture<Void> done = new CompletableFuture<>();
    final net.blantz.airouter.TestTokenStream.Handle handle =
        new net.blantz.airouter.TestTokenStream.Handle();
    final StringBuilder seen = new StringBuilder();
    // Gave up (timeout, interrupt) before any piece came: the first piece cancels instead.
    assertThrows(
        IllegalStateException.class,
        () -> early.await(CompletableFuture.failedFuture(new RuntimeException("timeout")), "x"));
    early
        .pieces(seen::append, done)
        .accept(
            new dev.langchain4j.model.chat.response.PartialResponse("late"),
            new dev.langchain4j.model.chat.response.PartialResponseContext(handle));
    assertTrue(handle.isCancelled());
    assertTrue(seen.isEmpty());

    // A piece came first, then the wait failed: cancelled at once, and only once.
    final StreamAwait.Cancel late = new StreamAwait.Cancel();
    final net.blantz.airouter.TestTokenStream.Handle second =
        new net.blantz.airouter.TestTokenStream.Handle();
    late.pieces(seen::append, done)
        .accept(
            new dev.langchain4j.model.chat.response.PartialResponse("x"),
            new dev.langchain4j.model.chat.response.PartialResponseContext(second));
    assertThrows(
        IllegalStateException.class,
        () -> late.await(CompletableFuture.failedFuture(new RuntimeException("gone")), "y"));
    assertTrue(second.isCancelled());
    late.cancel();
    assertTrue("x".contentEquals(seen));
  }

  @Test
  @DisplayName("a stream already cancelled is not cancelled again")
  void aCancelledStreamIsNotCancelledTwice() {
    final java.util.concurrent.atomic.AtomicInteger cancels =
        new java.util.concurrent.atomic.AtomicInteger();
    final dev.langchain4j.model.chat.response.StreamingHandle handle =
        new dev.langchain4j.model.chat.response.StreamingHandle() {
          @Override
          public void cancel() {
            cancels.incrementAndGet();
          }

          @Override
          public boolean isCancelled() {
            return cancels.get() > 0;
          }
        };
    final StreamAwait.Cancel cancel = new StreamAwait.Cancel();
    cancel
        .pieces(piece -> {}, new CompletableFuture<>())
        .accept(
            new dev.langchain4j.model.chat.response.PartialResponse("x"),
            new dev.langchain4j.model.chat.response.PartialResponseContext(handle));
    cancel.cancel();
    cancel.cancel();
    org.junit.jupiter.api.Assertions.assertEquals(1, cancels.get());
  }
}
