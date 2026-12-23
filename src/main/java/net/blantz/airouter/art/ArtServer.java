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
 * The art server's API ({@code art.url}): {@code POST /generate} answers a PNG once the picture is
 * made. The server keeps one model in memory and makes one picture at a time, so a call waits for
 * the pictures queued before it and for a model to load.
 */
@Component
public class ArtServer {

  private static final Logger log = LoggerFactory.getLogger(ArtServer.class);

  private final ArtProperties props;
  private final HttpClient http;
  private final ObjectMapper mapper = new ObjectMapper();

  /**
   * Creates the client.
   *
   * @param props the {@code art.*} settings
   */
  @Autowired
  public ArtServer(final ArtProperties props) {
    // HTTP/1.1: the server (Python's http.server) knows nothing of the default h2c upgrade.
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
   * @param props the {@code art.*} settings
   * @param http the client that reaches the art server
   */
  ArtServer(final ArtProperties props, final HttpClient http) {
    this.props = props;
    this.http = http;
  }

  /**
   * Whether the server holds a model in memory now.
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
      return Optional.of(mapper.readTree(res.body()).path("loaded").isTextual());
    } catch (IOException | IllegalArgumentException e) {
      return Optional.empty();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return Optional.empty();
    }
  }

  /**
   * Asks the server to give its model's memory back now ({@code POST /unload}). It refuses while it
   * paints, and a server from before Ai-router#41 doesn't know the call: either way the memory
   * comes back when the server has been idle for a while.
   */
  public void unload() {
    try {
      final HttpResponse<String> res =
          http.send(
              HttpRequest.newBuilder(URI.create(props.getUrl() + "/unload"))
                  .timeout(Duration.ofSeconds(30))
                  .POST(HttpRequest.BodyPublishers.noBody())
                  .build(),
              HttpResponse.BodyHandlers.ofString());
      log.info("Art: asked {} to give its memory back: HTTP {}", props.getUrl(), res.statusCode());
    } catch (IOException | IllegalArgumentException e) {
      log.debug("Art: {}/unload unreachable -- {}", props.getUrl(), e.toString());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  /**
   * Makes a picture and waits for it.
   *
   * @param kind {@code slide}, {@code cover} or {@code poster}: which model paints
   * @param prompt what to paint
   * @param width the picture's width in pixels
   * @param height the picture's height in pixels
   * @param seed the seed; the same request with the same seed gives the same picture
   * @param image a poster's photo, base64 of the image file; empty for the other kinds
   * @return the PNG file's bytes
   * @throws ArtException if the server refused, failed or answered no picture
   * @throws IOException if the server can't be reached or took longer than {@code art.timeout}
   * @throws InterruptedException if interrupted while waiting
   */
  byte[] paint(
      final String kind,
      final String prompt,
      final int width,
      final int height,
      final int seed,
      final String image)
      throws ArtException, IOException, InterruptedException {
    final ObjectNode json =
        mapper
            .createObjectNode()
            .put("kind", kind)
            .put("prompt", prompt)
            .put("width", width)
            .put("height", height)
            .put("seed", seed);
    if (!image.isEmpty()) json.put("image", image);
    final HttpResponse<byte[]> res =
        http.send(
            HttpRequest.newBuilder(URI.create(props.getUrl() + "/generate"))
                .timeout(props.getTimeout())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(json)))
                .build(),
            HttpResponse.BodyHandlers.ofByteArray());
    if (res.statusCode() != 200) {
      log.warn("Art: HTTP {} from {}/generate", res.statusCode(), props.getUrl());
      throw new ArtException("http_" + res.statusCode());
    }
    if (res.body().length == 0) throw new ArtException("no_image");
    return res.body();
  }
}
