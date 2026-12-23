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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Base64;
import java.util.Optional;
import net.blantz.airouter.config.LogCapture;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

@DisplayName("ImageCaptioner")
class ImageCaptionerTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();
  private static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G'};

  private final AppleRouteHandler apple = mock(AppleRouteHandler.class);

  private static JsonNode answer(final String content) throws Exception {
    return MAPPER.readTree(
        "{\"choices\":[{\"message\":{\"content\":" + MAPPER.writeValueAsString(content) + "}}]}");
  }

  @Test
  @DisplayName("sends the PNG as an image part to the apple route and returns its sentence")
  void captions() throws Exception {
    when(apple.passthrough(any(), eq(AppleRouteHandler.ALIAS)))
        .thenReturn(Optional.of(answer("A red barn in a snowy field at dusk.")));

    assertEquals(
        Optional.of("A red barn in a snowy field at dusk."),
        new ImageCaptioner(apple, true).caption(PNG));

    ArgumentCaptor<JsonNode> body = ArgumentCaptor.forClass(JsonNode.class);
    verify(apple).passthrough(body.capture(), eq(AppleRouteHandler.ALIAS));
    JsonNode parts = body.getValue().path("messages").path(0).path("content");
    assertTrue(parts.path(0).path("text").asText().contains("alt text"));
    assertEquals(
        "data:image/png;base64," + Base64.getEncoder().encodeToString(PNG),
        parts.path(1).path("image_url").path("url").asText());
    assertEquals(ImageCaptioner.MAX_TOKENS, body.getValue().path("max_tokens").asInt());
  }

  @Test
  @DisplayName("tidies the model's wrapping into one plain line")
  void tidies() {
    assertEquals("A cat on a windowsill.", ImageCaptioner.tidy("**A cat on a windowsill.**"));
    assertEquals("A cat on a windowsill.", ImageCaptioner.tidy("Alt text: A cat on a windowsill."));
    assertEquals(
        "A cat (tabby) on a windowsill.",
        ImageCaptioner.tidy("**Caption:** \"A cat [tabby] on a\nwindowsill.\""));
  }

  @Test
  @DisplayName("a long answer is cut at the limit")
  void capped() throws Exception {
    when(apple.passthrough(any(), any())).thenReturn(Optional.of(answer("word ".repeat(200))));
    assertTrue(
        new ImageCaptioner(apple, true).caption(PNG).orElseThrow().length()
            <= ImageCaptioner.MAX_LENGTH);
  }

  @Test
  @DisplayName("a caption of exactly the limit is kept whole")
  void aCaptionOfExactlyTheLimitIsKeptWhole() {
    final String caption = "a".repeat(ImageCaptioner.MAX_LENGTH);
    assertEquals(caption, ImageCaptioner.tidy(caption));
  }

  @Test
  @DisplayName("a longer caption is cut at its last space, or mid-word when it has none")
  void aLongerCaptionIsCutAtAWord() {
    final String words = "abcdef ".repeat(60);
    final String solid = "x".repeat(ImageCaptioner.MAX_LENGTH + 5);
    assertEquals("abcdef ".repeat(42).strip() + "…", ImageCaptioner.tidy(words), "word boundary");
    assertEquals(
        "x".repeat(ImageCaptioner.MAX_LENGTH - 1) + "…", ImageCaptioner.tidy(solid), "no space");
  }

  @Test
  @DisplayName("a failure, an empty answer or no route means no caption")
  void noCaption() throws Exception {
    when(apple.passthrough(any(), any())).thenThrow(new IllegalStateException("memory pressure"));
    assertEquals(Optional.empty(), new ImageCaptioner(apple, true).caption(PNG));

    AppleRouteHandler blank = mock(AppleRouteHandler.class);
    when(blank.passthrough(any(), any())).thenReturn(Optional.of(answer("  ")));
    assertEquals(Optional.empty(), new ImageCaptioner(blank, true).caption(PNG));

    AppleRouteHandler none = mock(AppleRouteHandler.class);
    when(none.passthrough(any(), any())).thenReturn(Optional.empty());
    assertEquals(Optional.empty(), new ImageCaptioner(none, true).caption(PNG));
  }

  @Test
  @DisplayName("the log says whether a caption came back, and how many milliseconds it took")
  void theLogSaysWhatCameBack() throws Exception {
    AppleRouteHandler blank = mock(AppleRouteHandler.class);
    when(blank.passthrough(any(), any())).thenReturn(Optional.of(answer("  ")));
    when(apple.passthrough(any(), any())).thenReturn(Optional.of(answer("A cat.")));
    try (LogCapture log = new LogCapture(ImageCaptioner.class)) {
      new ImageCaptioner(apple, true).caption(PNG);
      new ImageCaptioner(blank, true).caption(PNG);
      assertEquals(2, log.lines().size());
      assertTrue(
          log.lines().get(0).startsWith("ImageCaptioner: captioned in "), log.lines().get(0));
      assertTrue(
          log.lines().get(1).startsWith("ImageCaptioner: no caption in "), log.lines().get(1));
      for (final String line : log.lines()) {
        assertTrue(Long.parseLong(line.replaceAll(".* in (\\d+)ms$", "$1")) < 10_000, line);
      }
    }
  }

  @Test
  @DisplayName("turned off: never calls the model")
  void off() {
    AppleRouteHandler unused = mock(AppleRouteHandler.class);
    assertEquals(Optional.empty(), new ImageCaptioner(unused, false).caption(PNG));
    verifyNoInteractions(unused);
  }
}
