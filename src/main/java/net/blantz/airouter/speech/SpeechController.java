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
package net.blantz.airouter.speech;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.micrometer.core.instrument.Metrics;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code POST /v1/audio/speech}, OpenAI's text-to-speech request (cluster-build#19): {@code
 * {"input", "voice"?}} answered with WAV audio. The text is spoken by the mlx-audio server on this
 * host ({@code tts.url}) in a configured voice: the voice's reference clip and transcript go with
 * each request, so it sounds the same every time. {@code model} and {@code response_format} are
 * accepted and ignored: there is one model, and the answer is always WAV (MP3 would need ffmpeg on
 * the TTS host). Under {@code /v1} so Spock's CORS origin reaches it.
 */
@RestController
public class SpeechController {

  private static final Logger log = LoggerFactory.getLogger(SpeechController.class);

  private final SpeechProperties props;
  private final HttpClient http;
  private final ObjectMapper mapper = new ObjectMapper();

  /**
   * Creates the controller.
   *
   * @param props the {@code tts.*} settings
   */
  @Autowired
  public SpeechController(final SpeechProperties props) {
    // HTTP/1.1: the default h2c upgrade header makes the TTS server (uvicorn) refuse the body.
    this(
        props,
        HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5))
            .build());
  }

  /**
   * Creates the controller with its own HTTP client (tests).
   *
   * @param props the {@code tts.*} settings
   * @param http the client that reaches the TTS server
   */
  SpeechController(final SpeechProperties props, final HttpClient http) {
    this.props = props;
    this.http = http;
  }

  /**
   * Speaks {@code input}.
   *
   * @param body {@code {"input", "voice"?}}
   * @return 200 {@code audio/wav}; 400 for no input or too much; 503 when TTS is off, down or fails
   */
  @PostMapping("/v1/audio/speech")
  public ResponseEntity<?> speech(@RequestBody final JsonNode body) {
    final String input = body.path("input").asText("").strip();
    if (input.isEmpty()) return error(HttpStatus.BAD_REQUEST, "input is required");
    if (input.length() > props.getMaxInputChars()) {
      return error(
          HttpStatus.BAD_REQUEST,
          "input is longer than " + props.getMaxInputChars() + " characters");
    }
    if (props.getUrl().isBlank()) return error(HttpStatus.SERVICE_UNAVAILABLE, "TTS is off");
    final String name = voiceName(body.path("voice").asText(""));
    final SpeechProperties.Voice voice = props.getVoices().get(name);
    if (voice == null) return error(HttpStatus.SERVICE_UNAVAILABLE, "no voice configured");
    final long start = System.nanoTime();
    try {
      final HttpResponse<byte[]> res =
          http.send(request(input, voice), HttpResponse.BodyHandlers.ofByteArray());
      if (res.statusCode() != 200) {
        log.warn("TTS: HTTP {} from {}", res.statusCode(), props.getUrl());
        return failed("http_" + res.statusCode());
      }
      final long millis = (System.nanoTime() - start) / 1_000_000;
      Metrics.counter("airouter.tts", "result", "ok").increment();
      log.info(
          "TTS: {} chars in voice {}, {} ms, {} bytes",
          input.length(),
          name,
          millis,
          res.body().length);
      return ResponseEntity.ok()
          .contentType(MediaType.parseMediaType("audio/wav"))
          .body(res.body());
    } catch (IOException e) {
      log.warn("TTS: {} unreachable -- {}", props.getUrl(), e.toString());
      return failed("unreachable");
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return failed("interrupted");
    }
  }

  /** The named voice if configured, else the default. */
  private String voiceName(final String asked) {
    return props.getVoices().containsKey(asked) ? asked : props.getDefaultVoice();
  }

  private HttpRequest request(final String input, final SpeechProperties.Voice voice)
      throws IOException {
    final ObjectNode json =
        mapper
            .createObjectNode()
            .put("model", props.getModel())
            .put("input", input)
            .put("ref_audio", voice.getRefAudio())
            .put("ref_text", voice.getRefText())
            .put("lang_code", "en")
            .put("response_format", "wav");
    return HttpRequest.newBuilder(URI.create(props.getUrl() + "/v1/audio/speech"))
        .timeout(props.getTimeout())
        .header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(json)))
        .build();
  }

  private ResponseEntity<Map<String, String>> failed(final String why) {
    Metrics.counter("airouter.tts", "result", why).increment();
    return error(HttpStatus.SERVICE_UNAVAILABLE, "TTS failed");
  }

  private static ResponseEntity<Map<String, String>> error(
      final HttpStatus status, final String message) {
    return ResponseEntity.status(status).body(Map.of("error", message));
  }
}
