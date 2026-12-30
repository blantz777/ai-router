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
package net.blantz.airouter.music;

import com.fasterxml.jackson.databind.JsonNode;
import io.micrometer.core.instrument.Metrics;
import java.io.IOException;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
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
 * {@code POST /v1/audio/music}: {@code {"prompt", "lyrics", "duration"?, "bpm"?, "format"?}}
 * answered with the song's audio once it is made, a minute or two later. The song is made by the
 * ACE-Step server ({@code music.url}, on the 64 GB Studio); {@link MusicSwap} takes a chat model
 * out of that node's memory meanwhile. Music Maker is the caller.
 */
@RestController
public class MusicController {

  private static final Logger log = LoggerFactory.getLogger(MusicController.class);

  private static final Map<String, String> TYPES =
      Map.of("mp3", "audio/mpeg", "wav", "audio/wav", "flac", "audio/flac");

  private static final int MIN_SECONDS = 10;
  private static final int MIN_BPM = 30;
  private static final int MAX_BPM = 300;

  private final MusicProperties props;
  private final MusicServer server;
  private final MusicSwap swap;
  private final MediaTurns turns;

  /**
   * Creates the controller.
   *
   * @param props the {@code music.*} settings
   * @param server the music server
   * @param swap makes room for the music server's models
   * @param turns songs and pictures take turns where one machine can't hold both
   */
  public MusicController(
      final MusicProperties props,
      final MusicServer server,
      final MusicSwap swap,
      final MediaTurns turns) {
    this.props = props;
    this.server = server;
    this.swap = swap;
    this.turns = turns;
    turns.register(MediaTurns.Kind.SONG, server::unload);
  }

  /**
   * Makes a song.
   *
   * @param body {@code {"prompt", "lyrics", "duration"?, "bpm"?, "format"?}}
   * @return 200 with the audio; 400 for a request that can't be made; 503 when music is off, down
   *     or fails
   */
  @PostMapping("/v1/audio/music")
  public ResponseEntity<?> music(@RequestBody final JsonNode body) {
    final String prompt = body.path("prompt").asText("").strip();
    final String lyrics = body.path("lyrics").asText("").strip();
    if (prompt.isEmpty()) return error(HttpStatus.BAD_REQUEST, "prompt is required");
    if (lyrics.isEmpty()) return error(HttpStatus.BAD_REQUEST, "lyrics is required");
    if (prompt.length() > props.getMaxPromptChars()) {
      return error(
          HttpStatus.BAD_REQUEST,
          "prompt is longer than " + props.getMaxPromptChars() + " characters");
    }
    if (lyrics.length() > props.getMaxLyricsChars()) {
      return error(
          HttpStatus.BAD_REQUEST,
          "lyrics is longer than " + props.getMaxLyricsChars() + " characters");
    }
    final String format =
        body.path("format").asText(props.getFormat()).strip().toLowerCase(Locale.ROOT);
    final String type = TYPES.get(format);
    if (type == null) return error(HttpStatus.BAD_REQUEST, "format is mp3, wav or flac");
    if (props.getUrl().isBlank()) return error(HttpStatus.SERVICE_UNAVAILABLE, "music is off");
    final int seconds =
        Math.clamp(
            body.path("duration").asInt(props.getDefaultSeconds()),
            MIN_SECONDS,
            props.getMaxSeconds());
    final int bpm = body.path("bpm").asInt(0);
    final Song song =
        new Song(prompt, lyrics, seconds, bpm >= MIN_BPM && bpm <= MAX_BPM ? bpm : null, format);
    final long start = System.nanoTime();
    try {
      if (!turns.begin(MediaTurns.Kind.SONG, props.getTimeout())) {
        // The other kind's work on the same machine wasn't done in time.
        log.warn("Music: no turn -- the machine is still making pictures");
        return failed("busy");
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return failed("interrupted");
    }
    try {
      swap.begin();
    } catch (NodeBusyException e) {
      turns.end(MediaTurns.Kind.SONG);
      // The chat models' requests in flight weren't done in time: nothing was unloaded.
      log.warn("Music: no room -- {}", e.getMessage());
      return failed("busy");
    } catch (InterruptedException e) {
      turns.end(MediaTurns.Kind.SONG);
      Thread.currentThread().interrupt();
      return failed("interrupted");
    }
    try {
      if (!server.awaitReady()) return failed("unreachable");
      final byte[] audio = server.compose(song);
      Metrics.counter("airouter.music", "result", "ok").increment();
      log.info(
          "Music: {} s song, {} chars of lyrics, {} ms, {} bytes",
          seconds,
          lyrics.length(),
          Duration.ofNanos(System.nanoTime() - start).toMillis(),
          audio.length);
      return ResponseEntity.ok().contentType(MediaType.parseMediaType(type)).body(audio);
    } catch (MusicException e) {
      log.warn("Music: no song -- {}", e.reason());
      return failed(e.reason());
    } catch (IOException e) {
      log.warn("Music: {} unreachable -- {}", props.getUrl(), e.toString());
      return failed("unreachable");
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return failed("interrupted");
    } finally {
      swap.end();
      turns.end(MediaTurns.Kind.SONG);
    }
  }

  private ResponseEntity<Map<String, String>> failed(final String why) {
    Metrics.counter("airouter.music", "result", why).increment();
    return error(HttpStatus.SERVICE_UNAVAILABLE, "music failed");
  }

  private static ResponseEntity<Map<String, String>> error(
      final HttpStatus status, final String message) {
    return ResponseEntity.status(status).body(Map.of("error", message));
  }
}
