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
