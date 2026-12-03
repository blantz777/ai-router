package com.lantz.airouter.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("SpecialistCoalescer window")
class SpecialistCoalescerMutationTest {

  @Test
  @DisplayName("an answer exactly the window old is still shared with a duplicate")
  void windowIsInclusive() {
    final SpecialistCoalescer coalescer = new SpecialistCoalescer();
    final AtomicLong now = new AtomicLong(1_000);
    coalescer.useClock(now::get, 50);
    final AtomicBoolean duplicateRan = new AtomicBoolean();
    final AtomicBoolean timedOut = new AtomicBoolean();
    final String answer =
        coalescer.answer(
            "s:plan",
            () -> {
              now.addAndGet(SpecialistCoalescer.WINDOW_MS);
              // Same thread: the duplicate waits on this very call, so it can only time out.
              final IllegalStateException e =
                  assertThrows(
                      IllegalStateException.class,
                      () ->
                          coalescer.answer(
                              "s:plan",
                              () -> {
                                duplicateRan.set(true);
                                return "second";
                              }));
              timedOut.set(e.getMessage().contains("Timed out"));
              return "first";
            });
    assertEquals("first", answer);
    assertFalse(duplicateRan.get());
    assertTrue(timedOut.get());
  }
}
