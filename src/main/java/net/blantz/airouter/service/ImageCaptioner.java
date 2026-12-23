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

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Base64;
import java.util.Optional;
import java.util.regex.Pattern;
import net.blantz.airouter.tools.ImageCaptions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Describes a generated image in one sentence, for its alt text, with Apple's on-device model
 * through the {@code apple} route (Ai-router#6). Measured on 20 Flux images: about 3.3 s each, 18
 * fully right and 2 with a small slip, nothing invented; on images Flux got wrong it described what
 * was really drawn. A caption is optional: any failure (defiant refuses the model under memory
 * pressure, no Apple backend is up) means none. Turned off by {@code cluster.image.caption=false}.
 */
@Component
public class ImageCaptioner implements ImageCaptions {

  /** The longest caption kept, in characters. */
  static final int MAX_LENGTH = 300;

  /** The reply's token cap: one sentence. */
  static final int MAX_TOKENS = 80;

  static final String INSTRUCTION =
      "Write one sentence of alt text for this image. Describe only what is visible.";

  private static final Logger log = LoggerFactory.getLogger(ImageCaptioner.class);
  private static final ObjectMapper MAPPER = new ObjectMapper();

  // What the model wraps a short answer in: "**…**", "Alt text: …", "Caption: …".
  private static final Pattern LABEL =
      Pattern.compile("^(?:alt text|caption|description)\\s*:\\s*", Pattern.CASE_INSENSITIVE);

  private final AppleRouteHandler apple;
  private final boolean enabled;

  /**
   * Creates the captioner.
   *
   * @param apple the route to Apple's on-device model
   * @param enabled whether to caption at all ({@code cluster.image.caption})
   */
  public ImageCaptioner(
      final AppleRouteHandler apple,
      @Value("${cluster.image.caption:true}") final boolean enabled) {
    this.apple = apple;
    this.enabled = enabled;
  }

  /**
   * Captions a PNG.
   *
   * @param png the image's bytes
   * @return one plain sentence, or empty when captioning is off or fails
   */
  @Override
  public Optional<String> caption(final byte[] png) {
    if (!enabled) return Optional.empty();
    final ObjectNode body = MAPPER.createObjectNode();
    body.put("stream", false);
    body.put("max_tokens", MAX_TOKENS);
    final ArrayNode parts =
        body.putArray("messages").addObject().put("role", "user").putArray("content");
    parts.addObject().put("type", "text").put("text", INSTRUCTION);
    parts
        .addObject()
        .put("type", "image_url")
        .putObject("image_url")
        .put("url", "data:image/png;base64," + Base64.getEncoder().encodeToString(png));
    try {
      final long t = System.currentTimeMillis();
      final Optional<String> caption =
          apple
              .passthrough(body, AppleRouteHandler.ALIAS)
              .map(r -> r.path("choices").path(0).path("message").path("content").asText(""))
              .map(ImageCaptioner::tidy)
              .filter(c -> !c.isEmpty());
      log.info(
          "ImageCaptioner: {} in {}ms",
          caption.isPresent() ? "captioned" : "no caption",
          System.currentTimeMillis() - t);
      return caption;
    } catch (RuntimeException e) {
      log.warn("ImageCaptioner: no caption ({})", e.getMessage());
      return Optional.empty();
    }
  }

  /**
   * One plain line safe for Markdown alt text: no bold, label, quotes, line breaks or square
   * brackets, at most {@link #MAX_LENGTH} characters.
   *
   * @param raw the model's answer
   * @return the caption, possibly empty
   */
  static String tidy(final String raw) {
    String s = raw.replace("*", "").replaceAll("\\s+", " ").strip();
    s = LABEL.matcher(s).replaceFirst("");
    s = s.replaceAll("^[\"“”']+|[\"“”']+$", "").strip();
    s = s.replace('[', '(').replace(']', ')');
    if (s.length() > MAX_LENGTH) {
      final int cut = s.lastIndexOf(' ', MAX_LENGTH - 1);
      s = s.substring(0, cut > 0 ? cut : MAX_LENGTH - 1).strip() + "…";
    }
    return s;
  }
}
