package com.lantz.airouter.config;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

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
