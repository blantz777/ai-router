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
package net.blantz.airouter.art;

import com.fasterxml.jackson.databind.JsonNode;
import io.micrometer.core.instrument.Metrics;
import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import net.blantz.airouter.gate.NodeBusyException;
import net.blantz.airouter.registry.MediaTurns;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code POST /v1/images/art}: {@code {"kind", "prompt", "width"?, "height"?, "seed"?}} answered
 * with the picture as a PNG once it is made: under a minute for a slide, four to five minutes for a
 * cover, longer when the art server ({@code art.url}) has other pictures to make first. The callers
 * are Music Maker (covers for its songs, slides for its slideshows), Poster Maker (posters and its
 * other pictures, painted from a photo) and Spot the Difference (a scene and its changes).
 */
@RestController
public class ArtController {

  private static final Logger log = LoggerFactory.getLogger(ArtController.class);

  private static final String SLIDE = "slide";
  private static final String COVER = "cover";
  private static final String POSTER = "poster";

  private static final int MIN_SIDE = 256;
  private static final int MAX_SIDE = 1536;
  private static final int SIDE_STEP = 16;

  private final ArtProperties props;
  private final ArtServer server;
  private final ArtSwap swap;
  private final MediaTurns turns;

  /**
   * Creates the controller.
   *
   * @param props the {@code art.*} settings
   * @param server the art server
   * @param swap makes room for the art server's models
   * @param turns pictures and songs take turns where one machine can't hold both
   */
  public ArtController(
      final ArtProperties props,
      final ArtServer server,
      final ArtSwap swap,
      final MediaTurns turns) {
    this.props = props;
    this.server = server;
    this.swap = swap;
    this.turns = turns;
    turns.register(MediaTurns.Kind.PICTURE, server::unload);
  }

  /**
   * Makes a picture.
   *
   * @param body {@code {"kind", "prompt", "width"?, "height"?, "seed"?}}
   * @return 200 with the PNG; 400 for a request that can't be made; 503 when art is off, down or
   *     fails
   */
  @PostMapping("/v1/images/art")
  public ResponseEntity<?> art(@RequestBody final JsonNode body) {
    final String kind = body.path("kind").asText("");
    final boolean slide = SLIDE.equals(kind);
    final boolean poster = POSTER.equals(kind);
    if (!slide && !poster && !COVER.equals(kind)) {
      return error(HttpStatus.BAD_REQUEST, "kind is slide, cover or poster");
    }
    // A poster is painted from a photo of the people in it (base64 of the image file).
    final String image = poster ? body.path("image").asText("") : "";
    if (poster && image.isEmpty()) {
      return error(HttpStatus.BAD_REQUEST, "image is required for a poster");
    }
    if (image.length() > props.getMaxImageChars()) {
      return error(HttpStatus.BAD_REQUEST, "image is too large");
    }
    final String prompt = body.path("prompt").asText("").strip();
    if (prompt.isEmpty()) return error(HttpStatus.BAD_REQUEST, "prompt is required");
    if (prompt.length() > props.getMaxPromptChars()) {
      return error(
          HttpStatus.BAD_REQUEST,
          "prompt is longer than " + props.getMaxPromptChars() + " characters");
    }
    final int width =
        body.path("width")
            .asInt(
                slide
                    ? props.getSlideWidth()
                    : poster ? props.getPosterWidth() : props.getCoverWidth());
    final int height =
        body.path("height")
            .asInt(
                slide
                    ? props.getSlideHeight()
                    : poster ? props.getPosterHeight() : props.getCoverHeight());
    if (!sized(width)) return error(HttpStatus.BAD_REQUEST, side("width"));
    if (!sized(height)) return error(HttpStatus.BAD_REQUEST, side("height"));
    if (props.getUrl().isBlank()) return error(HttpStatus.SERVICE_UNAVAILABLE, "art is off");
    final int seed =
        body.path("seed").asInt(ThreadLocalRandom.current().nextInt(Integer.MAX_VALUE));
    final long start = System.nanoTime();
    try {
      if (!turns.begin(MediaTurns.Kind.PICTURE, props.getTimeout())) {
        // The other kind's work on the same machine wasn't done in time.
        log.warn("Art: no turn -- the machine is still making songs");
        return failed("busy");
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return failed("interrupted");
    }
    try {
      swap.begin();
    } catch (NodeBusyException e) {
      turns.end(MediaTurns.Kind.PICTURE);
      // The chat models' requests in flight weren't done in time: nothing was unloaded.
      log.warn("Art: no room -- {}", e.getMessage());
      return failed("busy");
    } catch (InterruptedException e) {
      turns.end(MediaTurns.Kind.PICTURE);
      Thread.currentThread().interrupt();
      return failed("interrupted");
    }
    try {
      final byte[] png = server.paint(kind, prompt, width, height, seed, image);
      Metrics.counter("airouter.art", "result", "ok").increment();
      log.info(
          "Art: {} {}x{}, {} ms, {} bytes",
          kind,
          width,
          height,
          Duration.ofNanos(System.nanoTime() - start).toMillis(),
          png.length);
      return ResponseEntity.ok().contentType(MediaType.IMAGE_PNG).body(png);
    } catch (ArtException e) {
      log.warn("Art: no picture -- {}", e.reason());
      return failed(e.reason());
    } catch (IOException e) {
      log.warn("Art: {} unreachable -- {}", props.getUrl(), e.toString());
      return failed("unreachable");
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return failed("interrupted");
    } finally {
      swap.end();
      turns.end(MediaTurns.Kind.PICTURE);
    }
  }

  /** Whether the art server takes a side of this many pixels. */
  private static boolean sized(final int side) {
    return side >= MIN_SIDE && side <= MAX_SIDE && side % SIDE_STEP == 0;
  }

  private static String side(final String name) {
    return name + " is a multiple of " + SIDE_STEP + " from " + MIN_SIDE + " to " + MAX_SIDE;
  }

  private ResponseEntity<Map<String, String>> failed(final String why) {
    Metrics.counter("airouter.art", "result", why).increment();
    return error(HttpStatus.SERVICE_UNAVAILABLE, "art failed");
  }

  private static ResponseEntity<Map<String, String>> error(
      final HttpStatus status, final String message) {
    return ResponseEntity.status(status).body(Map.of("error", message));
  }
}
