package com.lantz.airouter.mealie;

import java.net.ConnectException;
import java.net.http.HttpTimeoutException;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Turns technical failures (yt-dlp output, HTTP errors, timeouts) into plain sentences for the
 * recipe page, which is used by people who should never see a stack trace. The original message is
 * kept alongside as {@code detail} for the page's Advanced view.
 */
final class FriendlyErrors {

  static final String PRIVATE_POST =
      "This post is private, or Facebook wouldn't share it, so it can't be imported. If you can,"
          + " save the video to your phone and upload the file instead.";
  static final String NOT_A_VIDEO =
      "That link isn't a video we can open. Use the Share button on the video, tap Copy link,"
          + " and paste that.";
  static final String TOO_SLOW = "This took too long. Please try again in a few minutes.";
  static final String NO_RECIPE =
      "We couldn't find a recipe in this video. Nothing was said or written on screen.";
  static final String HELPER_DOWN =
      "The recipe helper isn't responding right now. Please try again in a few minutes.";
  static final String COOKBOOK_DOWN =
      "We couldn't reach your Mealie cookbook. Please try again in a few minutes.";
  static final String NEEDS_NAME = "Please give the recipe a name before saving.";

  private FriendlyErrors() {}

  /**
   * Builds the JSON error body for a failed request.
   *
   * @param e the failure
   * @param fallback the sentence to show when no specific explanation applies
   * @return {@code {"error": <plain sentence>, "detail": <original message>}}
   */
  static Map<String, Object> body(Throwable e, String fallback) {
    Map<String, Object> body = new HashMap<>();
    body.put("error", explain(e, fallback));
    body.put("detail", detail(e));
    return body;
  }

  /**
   * The original, technical message of {@code e} (or its class name when it has none).
   *
   * @param e the failure
   * @return the message for logs and the Advanced view
   */
  static String detail(Throwable e) {
    return e.getMessage() != null ? e.getMessage() : e.toString();
  }

  /**
   * A plain-language explanation of {@code e}.
   *
   * @param e the failure
   * @param fallback the sentence to use when nothing more specific matches
   * @return a sentence suitable for a non-technical reader
   */
  static String explain(Throwable e, String fallback) {
    String msg = detail(e).toLowerCase(Locale.ROOT);
    if (msg.contains("yt-dlp")) {
      if (msg.contains("unsupported url")) {
        return NOT_A_VIDEO;
      }
      if (msg.contains("timed out")) {
        return TOO_SLOW;
      }
      return PRIVATE_POST;
    }
    if (e instanceof IllegalArgumentException && msg.contains("http(s)")
        || msg.startsWith("invalid url")) {
      return NOT_A_VIDEO;
    }
    if (msg.startsWith("no speech")) {
      return NO_RECIPE;
    }
    if (msg.contains("must have a name")) {
      return NEEDS_NAME;
    }
    if (e instanceof HttpTimeoutException || msg.contains("timed out")) {
      return TOO_SLOW;
    }
    if (msg.startsWith("mealie")) {
      // A 4xx is about the content (e.g. a page Mealie can't read), not an outage.
      return msg.matches("(?s)mealie \\w+ error \\(4\\d\\d\\).*") ? fallback : COOKBOOK_DOWN;
    }
    if (e instanceof ConnectException
        || msg.startsWith("whisper api error")
        || msg.startsWith("anthropic api error")
        || msg.startsWith("vision api error")) {
      return HELPER_DOWN;
    }
    return fallback;
  }
}
