package com.lantz.airouter.rag;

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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Cross-encoder scoring model backed by a TEI (Text Embeddings Inference) reranker.
 *
 * <p>Calls {@code POST /rerank} on the TEI service with the query and all candidate chunks; returns
 * relevance scores in the same order as the input segments. Scores are in [0.0, 1.0] and represent
 * true relevance probabilities from {@code bge-reranker-v2-m3}.
 *
 * <p>On any I/O error or non-200 response, returns 0.0 for every segment so that the caller's
 * min-score filter drops all chunks rather than injecting potentially wrong context.
 */
public class TeiScoringModel {

  private static final Logger log = LoggerFactory.getLogger(TeiScoringModel.class);
  private static final ObjectMapper MAPPER = new ObjectMapper();

  private final String baseUrl;
  private final HttpClient httpClient;

  /**
   * Creates a model pointing at the given TEI service URL.
   *
   * @param baseUrl base URL of the TEI reranker service (e.g. {@code http://10.0.1.252:8090})
   */
  public TeiScoringModel(String baseUrl) {
    this.baseUrl = baseUrl;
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
  }

  /**
   * Scores each segment against the query. Returns a list of doubles in the same order as {@code
   * segments}; returns empty when {@code segments} is empty.
   *
   * @param segments candidate text segments
   * @param query the user's retrieval query
   * @return relevance scores in [0.0, 1.0], one per segment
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
              .timeout(Duration.ofSeconds(120))
              .build();
      HttpResponse<String> response =
          httpClient.send(request, HttpResponse.BodyHandlers.ofString());
      if (response.statusCode() != 200) {
        log.warn("TEI reranker HTTP {}: {}", response.statusCode(), response.body());
        return defaultScores(segments.size());
      }
      return parseScores(response.body(), segments.size());
    } catch (IOException e) {
      log.warn("TEI reranker I/O error — using default scores", e);
      return defaultScores(segments.size());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      log.warn("TEI reranker interrupted — using default scores", e);
      return defaultScores(segments.size());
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

  private static List<Double> defaultScores(int count) {
    List<Double> scores = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      scores.add(0.0);
    }
    return scores;
  }
}
