package com.lantz.airouter.service;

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
}
