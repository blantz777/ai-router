package com.lantz.airouter.service;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("SearchRewrite")
class SearchRewriteTest {

  @Test
  @DisplayName("an interrupted wait gives no rewrite and keeps the interrupt")
  void interrupted() {
    final SearchRewrite rewrite =
        new SearchRewrite(CompletableFuture::new, 60_000, System::currentTimeMillis);
    Thread.currentThread().interrupt();
    try {
      assertNull(rewrite.query());
      assertTrue(Thread.currentThread().isInterrupted());
    } finally {
      Thread.interrupted();
    }
  }

  @Test
  @DisplayName("a failed or cancelled rewrite gives no query")
  void failedOrCancelled() {
    assertNull(
        new SearchRewrite(
                () -> CompletableFuture.failedFuture(new IllegalStateException("model down")),
                1_000,
                System::currentTimeMillis)
            .query());
    final CompletableFuture<String> cancelled = new CompletableFuture<>();
    cancelled.cancel(true);
    assertNull(new SearchRewrite(() -> cancelled, 1_000, System::currentTimeMillis).query());
  }
}
