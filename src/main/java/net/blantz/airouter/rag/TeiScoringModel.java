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
package net.blantz.airouter.rag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.langchain4j.data.segment.TextSegment;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Cross-encoder scoring model backed by a TEI (Text Embeddings Inference) reranker.
 *
 * <p>Calls {@code POST /rerank} on the TEI service with the query and all candidate chunks; returns
 * relevance scores in the same order as the input segments. Scores are in [0.0, 1.0] and represent
 * true relevance probabilities from {@code bge-reranker-v2-m3}.
 *
 * <p>On an I/O error, a timeout or a non-200 response it throws {@link Unavailable} and counts
 * {@code airouter.reranker.failures}: the caller keeps the vector search's order (Ai-router#12).
 * Scoring every chunk 0.0 instead, as it once did, read as "no document matched".
 */
public class TeiScoringModel {

  private static final Logger log = LoggerFactory.getLogger(TeiScoringModel.class);
  private static final ObjectMapper MAPPER = new ObjectMapper();

  /** Timeout of one call when none is given. */
  static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(10);

  private final String baseUrl;
  private final HttpClient httpClient;
  private final Duration timeout;

  /** The reranker didn't answer with scores; the caller goes on without them. */
  public static class Unavailable extends RuntimeException {
    private static final long serialVersionUID = 1L;

    /**
     * Creates the failure.
     *
     * @param message what went wrong
     * @param cause the underlying error, or null
     */
    public Unavailable(final String message, final @Nullable Throwable cause) {
      super(message, cause);
    }
  }

  /**
   * Creates a model pointing at the given TEI service URL.
   *
   * @param baseUrl base URL of the TEI reranker service (e.g. {@code http://host:8090})
   */
  public TeiScoringModel(String baseUrl) {
    this(baseUrl, DEFAULT_TIMEOUT);
  }

  /**
   * Creates a model pointing at the given TEI service URL, with a timeout per call.
   *
   * @param baseUrl base URL of the TEI reranker service
   * @param timeout how long one call may take
   */
  public TeiScoringModel(String baseUrl, Duration timeout) {
    this.baseUrl = baseUrl;
    this.timeout = timeout;
    this.httpClient =
        HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(10))
            .build();
  }

  /**
   * Test constructor — injects a pre-built {@link HttpClient}.
   *
   * @param baseUrl base URL of the TEI reranker service
   * @param httpClient pre-configured HTTP client to use instead of building one
   */
  TeiScoringModel(String baseUrl, HttpClient httpClient) {
    this.baseUrl = baseUrl;
    this.httpClient = httpClient;
    this.timeout = DEFAULT_TIMEOUT;
  }

  /**
   * Scores each segment against the query. Returns a list of doubles in the same order as {@code
   * segments}; returns empty when {@code segments} is empty.
   *
   * @param segments candidate text segments
   * @param query the user's retrieval query
   * @return relevance scores in [0.0, 1.0], one per segment
   * @throws Unavailable when the reranker fails, times out or answers with an error
   */
  public List<Double> scoreAll(List<TextSegment> segments, String query) {
    if (segments.isEmpty()) {
      return Collections.emptyList();
    }
    try {
      String body = buildRequestBody(query, segments);
      HttpRequest request =
          HttpRequest.newBuilder()
              .uri(URI.create(baseUrl + "/rerank"))
              .header("Content-Type", "application/json")
              .POST(HttpRequest.BodyPublishers.ofString(body))
              .timeout(timeout)
              .build();
      HttpResponse<String> response =
          httpClient.send(request, HttpResponse.BodyHandlers.ofString());
      if (response.statusCode() != 200) {
        throw failed("HTTP " + response.statusCode() + ": " + response.body(), null);
      }
      return parseScores(response.body(), segments.size());
    } catch (IOException e) {
      throw failed(e.toString(), e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw failed("interrupted", e);
    }
  }

  private String buildRequestBody(String query, List<TextSegment> segments) throws IOException {
    ObjectNode root = MAPPER.createObjectNode();
    root.put("query", query);
    var texts = root.putArray("texts");
    for (TextSegment seg : segments) {
      texts.add(seg.text());
    }
    root.put("truncate", true);
    return MAPPER.writeValueAsString(root);
  }

  /**
   * Parses the TEI {@code /rerank} JSON response into a score list ordered by segment index. TEI
   * returns {@code [{index, score}]} in descending-score order; this method re-orders by the index
   * field to match the original input ordering.
   */
  static List<Double> parseScores(String json, int expectedCount) throws IOException {
    Double[] scores = new Double[expectedCount];
    for (JsonNode item : MAPPER.readTree(json)) {
      int index = item.get("index").asInt();
      double score = item.get("score").asDouble();
      if (index >= 0 && index < expectedCount) {
        scores[index] = score;
      }
    }
    List<Double> result = new ArrayList<>();
    for (Double s : scores) {
      result.add(s != null ? s : 0.0);
    }
    return result;
  }

  private static Unavailable failed(final String why, final @Nullable Throwable cause) {
    io.micrometer.core.instrument.Metrics.counter("airouter.reranker.failures").increment();
    log.warn("TEI reranker failed, keeping the vector order: {}", why);
    return new Unavailable("reranker failed: " + why, cause);
  }
}
