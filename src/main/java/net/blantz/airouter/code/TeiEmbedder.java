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
package net.blantz.airouter.code;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * A {@link CodeEmbedder} on a TEI-compatible {@code POST /embed}: the reranker service started with
 * {@code --embed-model} (Qwen3-Embedding-0.6B, cluster-build#26). The query prefix (Qwen3's
 * instruction) goes before each question; chunks are embedded as they are. A failed call throws
 * {@link IllegalStateException}.
 */
public class TeiEmbedder implements CodeEmbedder {

  private static final ObjectMapper MAPPER = new ObjectMapper();

  private final String baseUrl;
  private final String queryPrefix;
  private final Duration timeout;
  private final HttpClient http;
  private volatile int dimension;

  /**
   * Creates the embedder.
   *
   * @param baseUrl the service's base URL
   * @param queryPrefix put before each question
   * @param timeout how long one call may take
   */
  public TeiEmbedder(final String baseUrl, final String queryPrefix, final Duration timeout) {
    this(
        baseUrl,
        queryPrefix,
        timeout,
        HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(10))
            .build());
  }

  /**
   * Creates the embedder with a given HTTP client (tests).
   *
   * @param baseUrl the service's base URL
   * @param queryPrefix put before each question
   * @param timeout how long one call may take
   * @param http the client
   */
  TeiEmbedder(
      final String baseUrl,
      final String queryPrefix,
      final Duration timeout,
      final HttpClient http) {
    this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
    this.queryPrefix = queryPrefix == null ? "" : queryPrefix;
    this.timeout = timeout;
    this.http = http;
  }

  @Override
  public List<float[]> embedAll(final List<String> texts) {
    if (texts.isEmpty()) return List.of();
    final ObjectNode body = MAPPER.createObjectNode();
    final ArrayNode inputs = body.putArray("inputs");
    texts.forEach(inputs::add);
    body.put("normalize", true);
    body.put("truncate", true);
    final String answer;
    try {
      final HttpResponse<String> response =
          http.send(
              HttpRequest.newBuilder(URI.create(baseUrl + "/embed"))
                  .header("Content-Type", "application/json")
                  .timeout(timeout)
                  .POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(body)))
                  .build(),
              HttpResponse.BodyHandlers.ofString());
      if (response.statusCode() != 200) {
        throw new IllegalStateException(
            "embedding service answered HTTP " + response.statusCode() + ": " + response.body());
      }
      answer = response.body();
    } catch (IOException e) {
      throw new IllegalStateException("embedding service failed: " + e, e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("interrupted while embedding", e);
    }
    return vectors(answer, texts.size());
  }

  private static List<float[]> vectors(final String answer, final int expected) {
    final JsonNode root;
    try {
      root = MAPPER.readTree(answer);
    } catch (IOException e) {
      throw new IllegalStateException("embedding service sent no JSON: " + e.getMessage(), e);
    }
    if (!root.isArray() || root.size() != expected) {
      throw new IllegalStateException(
          "embedding service sent " + root.size() + " vectors for " + expected + " inputs");
    }
    final List<float[]> out = new ArrayList<>(expected);
    for (final JsonNode row : root) {
      final float[] v = new float[row.size()];
      for (int i = 0; i < v.length; i++) v[i] = (float) row.get(i).asDouble();
      out.add(v);
    }
    return out;
  }

  @Override
  public float[] embedQuery(final String question) {
    return embedAll(List.of(queryPrefix + question)).get(0);
  }

  @Override
  public int dimension() {
    if (dimension == 0) dimension = embedAll(List.of("dimension")).get(0).length;
    return dimension;
  }
}
