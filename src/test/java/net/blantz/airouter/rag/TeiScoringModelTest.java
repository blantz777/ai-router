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

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static net.blantz.airouter.TestNet.LOOPBACK;
import static org.junit.jupiter.api.Assertions.*;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import dev.langchain4j.data.segment.TextSegment;
import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;

@DisplayName("TeiScoringModel")
class TeiScoringModelTest {

  @Nested
  @DisplayName("scoreAll (WireMock)")
  class ScoreAll {

    private WireMockServer wireMock;
    private TeiScoringModel model;

    @BeforeEach
    void setUp() {
      wireMock =
          new WireMockServer(WireMockConfiguration.options().dynamicPort().bindAddress(LOOPBACK));
      wireMock.start();
      model = new TeiScoringModel("http://" + LOOPBACK + ":" + wireMock.port());
    }

    @AfterEach
    void tearDown() {
      wireMock.stop();
    }

    @Test
    @DisplayName("returns empty list when segments is empty")
    void emptySegments() {
      List<Double> scores = model.scoreAll(List.of(), "any query");
      assertTrue(scores.isEmpty());
    }

    @Test
    @DisplayName("returns scores in input order (TEI may return out of index order)")
    void returnsScoresInInputOrder() {
      // TEI returns in descending score order; index 1 has the higher score
      String body = "[{\"index\":1,\"score\":0.9},{\"index\":0,\"score\":0.02}]";
      wireMock.stubFor(
          post(urlPathEqualTo("/rerank")).willReturn(aResponse().withStatus(200).withBody(body)));

      List<TextSegment> segments =
          List.of(TextSegment.from("Star Wars text"), TextSegment.from("Flash TV series text"));

      List<Double> scores = model.scoreAll(segments, "Flash TV series");

      assertAll(
          () -> assertEquals(2, scores.size()),
          () -> assertEquals(0.02, scores.get(0), 1e-9),
          () -> assertEquals(0.9, scores.get(1), 1e-9));
    }

    @Test
    @DisplayName("throws Unavailable on a non-200 response")
    void httpErrorThrows() {
      wireMock.stubFor(
          post(urlPathEqualTo("/rerank"))
              .willReturn(aResponse().withStatus(503).withBody("Service Unavailable")));

      List<TextSegment> segments =
          List.of(TextSegment.from("chunk A"), TextSegment.from("chunk B"));
      TeiScoringModel.Unavailable e =
          assertThrows(
              TeiScoringModel.Unavailable.class, () -> model.scoreAll(segments, "some query"));
      assertTrue(e.getMessage().contains("HTTP 503"));
    }

    @Test
    @DisplayName("a slow reranker times out instead of stalling the chat (Ai-router#12)")
    void slowRerankerTimesOut() {
      wireMock.stubFor(
          post(urlPathEqualTo("/rerank"))
              .willReturn(aResponse().withStatus(200).withBody("[]").withFixedDelay(2000)));
      TeiScoringModel quick =
          new TeiScoringModel(
              "http://" + LOOPBACK + ":" + wireMock.port(), java.time.Duration.ofMillis(200));

      assertThrows(
          TeiScoringModel.Unavailable.class,
          () -> quick.scoreAll(List.of(TextSegment.from("a")), "q"));
    }

    @Test
    @DisplayName("sends truncate=true and correct JSON body")
    void sendsCorrectRequestBody() {
      wireMock.stubFor(
          post(urlPathEqualTo("/rerank"))
              .willReturn(aResponse().withStatus(200).withBody("[{\"index\":0,\"score\":0.75}]")));

      model.scoreAll(List.of(TextSegment.from("my chunk")), "my query");

      wireMock.verify(
          postRequestedFor(urlPathEqualTo("/rerank"))
              .withHeader("Content-Type", containing("application/json"))
              .withRequestBody(containing("\"query\":\"my query\""))
              .withRequestBody(containing("\"texts\":[\"my chunk\"]"))
              .withRequestBody(containing("\"truncate\":true")));
    }
  }

  @Nested
  @DisplayName("scoreAll (mocked HttpClient)")
  @ExtendWith(MockitoExtension.class)
  class ScoreAllMocked {

    @Mock private HttpClient httpClient;

    @Test
    @DisplayName("throws Unavailable on IOException")
    void ioExceptionThrows() throws Exception {
      Mockito.when(httpClient.send(Mockito.any(HttpRequest.class), Mockito.any()))
          .thenThrow(new IOException("connection refused"));

      TeiScoringModel model = new TeiScoringModel("http://10.0.1.252:8090", httpClient);

      assertThrows(
          TeiScoringModel.Unavailable.class,
          () -> model.scoreAll(List.of(TextSegment.from("chunk")), "query"));
    }

    @Test
    @DisplayName("counts each failure in airouter.reranker.failures")
    void failureCounted() throws Exception {
      Mockito.when(httpClient.send(Mockito.any(HttpRequest.class), Mockito.any()))
          .thenThrow(new IOException("connection refused"));
      final io.micrometer.core.instrument.simple.SimpleMeterRegistry registry =
          new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
      io.micrometer.core.instrument.Metrics.addRegistry(registry);
      try {
        TeiScoringModel model = new TeiScoringModel("http://10.0.1.252:8090", httpClient);
        assertThrows(
            TeiScoringModel.Unavailable.class,
            () -> model.scoreAll(List.of(TextSegment.from("chunk")), "query"));
        assertEquals(1.0, registry.get("airouter.reranker.failures").counter().count(), 1e-9);
      } finally {
        io.micrometer.core.instrument.Metrics.removeRegistry(registry);
      }
    }

    @Test
    @DisplayName("throws Unavailable and restores interrupt flag on InterruptedException")
    void interruptedExceptionThrows() throws Exception {
      Mockito.when(httpClient.send(Mockito.any(HttpRequest.class), Mockito.any()))
          .thenThrow(new InterruptedException("interrupted"));

      TeiScoringModel model = new TeiScoringModel("http://10.0.1.252:8090", httpClient);

      assertThrows(
          TeiScoringModel.Unavailable.class,
          () -> model.scoreAll(List.of(TextSegment.from("chunk")), "query"));
      assertTrue(Thread.interrupted(), "interrupt flag must be restored");
    }
  }

  @Nested
  @DisplayName("parseScores (static helper)")
  class ParseScores {

    @Test
    @DisplayName("assigns scores by index, not by position in response array")
    void byIndex() throws IOException {
      String json =
          "[{\"index\":2,\"score\":0.8},{\"index\":0,\"score\":0.1},{\"index\":1,\"score\":0.5}]";
      List<Double> scores = TeiScoringModel.parseScores(json, 3);
      assertAll(
          () -> assertEquals(0.1, scores.get(0), 1e-9),
          () -> assertEquals(0.5, scores.get(1), 1e-9),
          () -> assertEquals(0.8, scores.get(2), 1e-9));
    }

    @Test
    @DisplayName("fills 0.0 for any index not present in the response")
    void missingIndexDefaultsToZero() throws IOException {
      String json = "[{\"index\":0,\"score\":0.9}]";
      List<Double> scores = TeiScoringModel.parseScores(json, 2);
      assertAll(
          () -> assertEquals(0.9, scores.get(0), 1e-9),
          () -> assertEquals(0.0, scores.get(1), 1e-9));
    }

    @Test
    @DisplayName("ignores entries with out-of-range index (too large)")
    void outOfRangeIndexIgnored() throws IOException {
      String json = "[{\"index\":5,\"score\":0.99},{\"index\":0,\"score\":0.3}]";
      List<Double> scores = TeiScoringModel.parseScores(json, 2);
      assertAll(
          () -> assertEquals(2, scores.size()),
          () -> assertEquals(0.3, scores.get(0), 1e-9),
          () -> assertEquals(0.0, scores.get(1), 1e-9));
    }

    @Test
    @DisplayName("ignores an entry whose index equals the count")
    void indexAtCountIgnored() throws IOException {
      String json = "[{\"index\":1,\"score\":0.99},{\"index\":0,\"score\":0.42}]";
      List<Double> scores = TeiScoringModel.parseScores(json, 1);
      assertEquals(List.of(0.42), scores);
    }

    @Test
    @DisplayName("ignores entries with negative index")
    void negativeIndexIgnored() throws IOException {
      String json = "[{\"index\":-1,\"score\":0.99},{\"index\":0,\"score\":0.42}]";
      List<Double> scores = TeiScoringModel.parseScores(json, 1);
      assertAll(
          () -> assertEquals(1, scores.size()), () -> assertEquals(0.42, scores.get(0), 1e-9));
    }
  }
}
