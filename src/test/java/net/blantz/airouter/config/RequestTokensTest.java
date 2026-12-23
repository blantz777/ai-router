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
package net.blantz.airouter.config;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

@DisplayName("RequestTokens")
class RequestTokensTest {

  @Test
  @DisplayName("adds up the calls made while counting, and nested counts add to the outer one")
  void counts() {
    RequestTokens.add(1, 1); // nothing counted outside a count
    final RequestTokens.Counted<String> outer =
        RequestTokens.count(
            () -> {
              RequestTokens.add(10, 2);
              RequestTokens.add(null, 3);
              final RequestTokens.Counted<Integer> inner =
                  RequestTokens.count(
                      () -> {
                        RequestTokens.add(5, null);
                        return 1;
                      });
              assertEquals(5, inner.inputTokens());
              assertNull(inner.outputTokens());
              return "answer";
            });
    assertAll(
        () -> assertEquals("answer", outer.value()),
        () -> assertEquals(15, outer.inputTokens()),
        () -> assertEquals(5, outer.outputTokens()));

    final RequestTokens.Counted<String> none = RequestTokens.count(() -> "x");
    assertNull(none.inputTokens());
    assertNull(none.outputTokens());
  }

  // Request threads are pooled: a tally left behind would stay on the thread for good.
  @Test
  @DisplayName("a count leaves nothing behind on its thread; after a nested one, the outer adds up")
  void aCountLeavesNothingBehindOnItsThread() throws Exception {
    final AtomicReference<Object> failure = new AtomicReference<>();
    final Thread t =
        Thread.ofPlatform()
            .start(
                () -> {
                  try {
                    RequestTokens.add(1, 1); // nothing is being counted: ignored
                    final RequestTokens.Counted<String> outer =
                        RequestTokens.count(
                            () -> {
                              RequestTokens.count(() -> 1);
                              RequestTokens.add(100, 7);
                              return "x";
                            });
                    assertEquals(100, outer.inputTokens());
                    assertEquals(7, outer.outputTokens());
                    assertNull(tallyOfThisThread().get());
                  } catch (Throwable e) {
                    failure.set(e);
                  }
                });
    t.join();
    assertNull(failure.get());
  }

  @SuppressWarnings("unchecked")
  private static ThreadLocal<Integer[]> tallyOfThisThread() {
    return (ThreadLocal<Integer[]>) ReflectionTestUtils.getField(RequestTokens.class, "CURRENT");
  }

  @Test
  @DisplayName("a failing call still ends the count")
  void failure() {
    assertThrows(
        IllegalStateException.class,
        () ->
            RequestTokens.count(
                () -> {
                  throw new IllegalStateException("boom");
                }));
    RequestTokens.add(1, 1);
    assertNull(RequestTokens.count(() -> "x").inputTokens());
  }
}
