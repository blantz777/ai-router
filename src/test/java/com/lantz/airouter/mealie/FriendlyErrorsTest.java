package com.lantz.airouter.mealie;

import static org.junit.jupiter.api.Assertions.*;

import java.net.ConnectException;
import java.net.http.HttpTimeoutException;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("FriendlyErrors")
class FriendlyErrorsTest {

  private static final String FALLBACK = "fallback";

  private static String explain(Exception e) {
    return FriendlyErrors.explain(e, FALLBACK);
  }

  @Test
  @DisplayName("yt-dlp failures become private-post, not-a-video, or too-slow messages")
  void ytDlp() {
    assertEquals(
        FriendlyErrors.PRIVATE_POST,
        explain(new RuntimeException("yt-dlp failed (exit 1): ERROR: [facebook] login required")));
    assertEquals(
        FriendlyErrors.NOT_A_VIDEO,
        explain(new RuntimeException("yt-dlp failed (exit 1): ERROR: Unsupported URL: x")));
    assertEquals(
        FriendlyErrors.TOO_SLOW, explain(new RuntimeException("yt-dlp timed out after 300s")));
  }

  @Test
  @DisplayName("bad links, empty videos and missing names get specific messages")
  void contentProblems() {
    assertEquals(
        FriendlyErrors.NOT_A_VIDEO,
        explain(new IllegalArgumentException("URL must be an http(s) link: ftp://x")));
    assertEquals(
        FriendlyErrors.NOT_A_VIDEO, explain(new IllegalArgumentException("Invalid URL: x")));
    assertEquals(
        FriendlyErrors.NO_RECIPE,
        explain(new IllegalStateException("No speech or on-screen text found in the video")));
    assertEquals(
        FriendlyErrors.NEEDS_NAME,
        explain(new IllegalArgumentException("Recipe must have a name")));
  }

  @Test
  @DisplayName("timeouts and outages get try-again messages")
  void outages() {
    assertEquals(FriendlyErrors.TOO_SLOW, explain(new HttpTimeoutException("request timed out")));
    assertEquals(FriendlyErrors.HELPER_DOWN, explain(new ConnectException()));
    assertEquals(
        FriendlyErrors.HELPER_DOWN, explain(new RuntimeException("Whisper API error (500)")));
    assertEquals(
        FriendlyErrors.HELPER_DOWN, explain(new RuntimeException("Anthropic API error (502): x")));
    assertEquals(
        FriendlyErrors.HELPER_DOWN, explain(new RuntimeException("Vision API error (503)")));
    assertEquals(
        FriendlyErrors.COOKBOOK_DOWN, explain(new RuntimeException("Mealie API error (500): x")));
  }

  @Test
  @DisplayName("Mealie 4xx errors are about the content, so they use the fallback")
  void mealieClientError() {
    assertEquals(
        FALLBACK, explain(new RuntimeException("Mealie API error (400): {\"detail\":\n\"x\"}")));
    assertEquals(FALLBACK, explain(new RuntimeException("Mealie PATCH error (422): bad")));
  }

  @Test
  @DisplayName("unrecognised errors and other IllegalArgumentExceptions use the fallback")
  void fallback() {
    assertEquals(FALLBACK, explain(new RuntimeException("something odd")));
    assertEquals(FALLBACK, explain(new IllegalArgumentException("other")));
  }

  @Test
  @DisplayName("body carries the plain message and the technical detail")
  void body() {
    Map<String, Object> body =
        FriendlyErrors.body(new RuntimeException("Whisper API error (500)"), FALLBACK);
    assertEquals(FriendlyErrors.HELPER_DOWN, body.get("error"));
    assertEquals("Whisper API error (500)", body.get("detail"));
    assertEquals(
        "java.lang.IllegalStateException", FriendlyErrors.detail(new IllegalStateException()));
  }
}
