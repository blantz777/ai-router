package com.lantz.airouter.service;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("ImageCaptioner.tidy length limit")
class ImageCaptionerMutationTest {

  @Test
  @DisplayName("a caption of exactly the limit is kept whole")
  void exactlyTheLimit() {
    final String s = "a".repeat(ImageCaptioner.MAX_LENGTH);
    assertEquals(s, ImageCaptioner.tidy(s));
  }

  @Test
  @DisplayName("a long caption is cut at its last space, or hard when it has none")
  void cuts() {
    final String words = "abcdef ".repeat(60);
    final String solid = "x".repeat(ImageCaptioner.MAX_LENGTH + 5);
    assertAll(
        () ->
            assertEquals(
                "abcdef ".repeat(42).strip() + "…", ImageCaptioner.tidy(words), "word boundary"),
        () ->
            assertEquals(
                "x".repeat(ImageCaptioner.MAX_LENGTH - 1) + "…",
                ImageCaptioner.tidy(solid),
                "no space"));
  }
}
