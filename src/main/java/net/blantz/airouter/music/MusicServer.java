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
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * The ACE-Step 1.5 server's job API ({@code music.url}): {@code POST /release_task} queues a song,
 * {@code POST /query_result} tells how it is doing, {@code GET /v1/audio} hands over the file, and
 * {@code GET /health} says whether the server has its models in memory. The program that runs it
 * has a port of its own ({@code music.control-url}) for {@code POST /unload}.
 */
@Component
public class MusicServer {

  private static final Logger log = LoggerFactory.getLogger(MusicServer.class);

  /** A job's {@code status} while it is queued or running; 1 is done, anything else failed. */
  private static final int RUNNING = 0;

  private static final int DONE = 1;

  private final MusicProperties props;
  private final HttpClient http;
  private final ObjectMapper mapper = new ObjectMapper();

  /**
   * Creates the client.
   *
   * @param props the {@code music.*} settings
   */
  @Autowired
  public MusicServer(final MusicProperties props) {
    // HTTP/1.1: the default h2c upgrade header makes the server (uvicorn) refuse the body.
    this(
        props,
        HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5))
            .build());
  }

  /**
   * Creates the client with its own HTTP client (tests).
   *
   * @param props the {@code music.*} settings
   * @param http the client that reaches the music server
   */
  MusicServer(final MusicProperties props, final HttpClient http) {
    this.props = props;
    this.http = http;
  }

  /**
   * Whether the server has its models in memory.
   *
   * @return true or false as {@code /health} says; empty when the server doesn't answer
   */
  public Optional<Boolean> loaded() {
    try {
      final HttpResponse<String> res =
          http.send(
              HttpRequest.newBuilder(URI.create(props.getUrl() + "/health"))
                  .timeout(Duration.ofSeconds(5))
                  .GET()
                  .build(),
              HttpResponse.BodyHandlers.ofString());
      if (res.statusCode() != 200) return Optional.empty();
      return Optional.of(
          mapper.readTree(res.body()).path("data").path("models_initialized").asBoolean(false));
    } catch (IOException | IllegalArgumentException e) {
      return Optional.empty();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return Optional.empty();
    }
  }

  /**
   * Asks the program that runs the server to give the models' memory back now ({@code POST /unload}
   * at {@code music.control-url}; cluster-build#92). It refuses while a song is made or waits, and
   * with no control URL nothing is asked: either way the memory comes back when the server has been
   * idle for a while.
   */
  public void unload() {
    if (props.getControlUrl().isBlank()) return;
    try {
      final HttpResponse<String> res =
          http.send(
              HttpRequest.newBuilder(URI.create(props.getControlUrl() + "/unload"))
                  .timeout(Duration.ofSeconds(40))
                  .POST(HttpRequest.BodyPublishers.noBody())
                  .build(),
              HttpResponse.BodyHandlers.ofString());
      log.info(
          "Music: asked {} to give its memory back: HTTP {}",
          props.getControlUrl(),
          res.statusCode());
    } catch (IOException | IllegalArgumentException e) {
      log.debug("Music: {}/unload unreachable -- {}", props.getControlUrl(), e.toString());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  /**
   * Waits for the server to answer {@code /health}: it restarts to give its memory back after a
   * song, and takes about 5 s to come up.
   *
   * @return false when it didn't answer within {@code music.ready-timeout}
   * @throws InterruptedException if interrupted while waiting
   */
  boolean awaitReady() throws InterruptedException {
    final long deadline = System.nanoTime() + props.getReadyTimeout().toNanos();
    while (loaded().isEmpty()) {
      if (System.nanoTime() >= deadline) return false;
      Thread.sleep(props.getPollInterval());
    }
    return true;
  }

  /**
   * Makes a song and waits for it.
   *
   * @param song what to make
   * @return the audio file's bytes
   * @throws MusicException if the server refused, failed or took longer than {@code music.timeout}
   * @throws IOException if the server can't be reached
   * @throws InterruptedException if interrupted while waiting
   */
  byte[] compose(final Song song) throws MusicException, IOException, InterruptedException {
    final String task = post("/release_task", body(song)).path("data").path("task_id").asText("");
    if (task.isEmpty()) throw new MusicException("refused");
    final ObjectNode query = mapper.createObjectNode();
    query.putArray("task_id_list").add(task);
    final long deadline = System.nanoTime() + props.getTimeout().toNanos();
    while (true) {
      Thread.sleep(props.getPollInterval());
      final JsonNode job = post("/query_result", query).path("data").path(0);
      final int status = job.path("status").asInt(RUNNING);
      if (status == DONE) return audio(job);
      if (status != RUNNING) throw new MusicException("failed");
      if (System.nanoTime() >= deadline) throw new MusicException("timeout");
    }
  }

  private ObjectNode body(final Song song) {
    final ObjectNode json =
        mapper
            .createObjectNode()
            .put("prompt", song.prompt())
            .put("lyrics", song.lyrics())
            .put("audio_duration", song.seconds())
            .put("vocal_language", "en")
            .put("audio_format", song.format())
            .put("batch_size", 1)
            // The planner picks key, time signature and (when not given) tempo, and lays out the
            // song; it leaves the style and the language as sent.
            .put("thinking", true)
            .put("use_cot_caption", false)
            .put("use_cot_language", false);
    if (song.bpm() != null) json.put("bpm", song.bpm());
    if (props.getInferenceSteps() > 0) json.put("inference_steps", props.getInferenceSteps());
    return json;
  }

  /** The finished job's file: {@code result} is a JSON array, as text, of the takes. */
  private byte[] audio(final JsonNode job)
      throws MusicException, IOException, InterruptedException {
    final String file =
        mapper.readTree(job.path("result").asText("[]")).path(0).path("file").asText("");
    if (file.isEmpty()) throw new MusicException("no_audio");
    final HttpResponse<byte[]> res =
        http.send(
            HttpRequest.newBuilder(URI.create(props.getUrl() + file))
                .timeout(props.getCallTimeout())
                .GET()
                .build(),
            HttpResponse.BodyHandlers.ofByteArray());
    if (res.statusCode() != 200 || res.body().length == 0) {
      log.warn("Music: HTTP {} for the audio file", res.statusCode());
      throw new MusicException("no_audio");
    }
    return res.body();
  }

  private JsonNode post(final String path, final JsonNode json)
      throws MusicException, IOException, InterruptedException {
    final HttpResponse<String> res =
        http.send(
            HttpRequest.newBuilder(URI.create(props.getUrl() + path))
                .timeout(props.getCallTimeout())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(json)))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    if (res.statusCode() != 200) {
      log.warn("Music: HTTP {} from {}{}", res.statusCode(), props.getUrl(), path);
      throw new MusicException("http_" + res.statusCode());
    }
    return mapper.readTree(res.body());
  }
}
