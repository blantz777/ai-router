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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.SettableFuture;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.model.embedding.onnx.allminilml6v2.AllMiniLmL6V2EmbeddingModel;
import dev.langchain4j.model.output.Response;
import io.qdrant.client.QdrantClient;
import io.qdrant.client.grpc.Points.ScoredPoint;
import io.qdrant.client.grpc.Points.SearchPoints;
import java.util.List;
import net.blantz.airouter.config.QdrantConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
@DisplayName("RagProbe")
class RagProbeTest {

  @Mock private QdrantClient qdrantClient;
  @Mock private AllMiniLmL6V2EmbeddingModel embeddingModel;

  private RagProbe probe(final double minScore) {
    final QdrantConfig config = new QdrantConfig();
    config.setCollection("documents_v2");
    return new RagProbe(qdrantClient, embeddingModel, config, minScore, 0.65);
  }

  @SuppressWarnings({"unchecked", "rawtypes"})
  private void stubEmbedding() {
    final Response<Embedding> resp = Response.from(Embedding.from(new float[] {0.1f, 0.2f}));
    when(embeddingModel.embed(anyString())).thenReturn((Response) resp);
  }

  private void stubTopScore(final float... scores) {
    final List<ScoredPoint> points =
        java.util.Arrays.stream(toObjects(scores))
            .map(s -> ScoredPoint.newBuilder().setScore(s).build())
            .toList();
    when(qdrantClient.searchAsync(any(SearchPoints.class)))
        .thenReturn(Futures.immediateFuture(points));
  }

  private static Float[] toObjects(final float... values) {
    final Float[] out = new Float[values.length];
    for (int i = 0; i < values.length; i++) out[i] = values[i];
    return out;
  }

  @AfterEach
  void clearInterrupt() {
    Thread.interrupted();
  }

  @Test
  @DisplayName("top score at or above the threshold is a match; searches top-1 in the collection")
  void matchAtThreshold() {
    stubEmbedding();
    stubTopScore(0.60f);

    assertTrue(probe(0.60).hasRelevantDocuments("What is IDIC?"));

    final ArgumentCaptor<SearchPoints> req = ArgumentCaptor.forClass(SearchPoints.class);
    verify(qdrantClient).searchAsync(req.capture());
    assertEquals("documents_v2", req.getValue().getCollectionName());
    assertEquals(1, req.getValue().getLimit());
    assertEquals(2, req.getValue().getVectorCount());
  }

  @Test
  @DisplayName("top score below the threshold is not a match")
  void belowThreshold() {
    stubEmbedding();
    stubTopScore(0.58f);
    assertFalse(probe(0.60).hasRelevantDocuments("What is the capital of France?"));
  }

  @Test
  @DisplayName("an empty collection is not a match")
  void noResults() {
    stubEmbedding();
    stubTopScore();
    assertFalse(probe(0.60).hasRelevantDocuments("anything?"));
  }

  @Test
  @DisplayName("a threshold of 0 or less disables the probe without searching")
  void disabled() {
    assertFalse(probe(0).hasRelevantDocuments("What is IDIC?"));
    verifyNoInteractions(qdrantClient, embeddingModel);
  }

  @Test
  @DisplayName("null or blank prompts are not a match")
  void blankPrompt() {
    final RagProbe p = probe(0.60);
    assertFalse(p.hasRelevantDocuments(null));
    assertFalse(p.hasRelevantDocuments("  "));
    verifyNoInteractions(qdrantClient, embeddingModel);
  }

  @Test
  @DisplayName("a failed search is not a match")
  void searchFailure() {
    stubEmbedding();
    when(qdrantClient.searchAsync(any(SearchPoints.class)))
        .thenReturn(Futures.immediateFailedFuture(new IllegalStateException("qdrant down")));
    assertFalse(probe(0.60).hasRelevantDocuments("What is IDIC?"));
  }

  @Test
  @DisplayName("an interrupted wait is not a match and keeps the interrupt flag")
  void interrupted() {
    stubEmbedding();
    when(qdrantClient.searchAsync(any(SearchPoints.class)))
        .thenReturn(SettableFuture.<List<ScoredPoint>>create());
    Thread.currentThread().interrupt();

    assertFalse(probe(0.60).hasRelevantDocuments("What is IDIC?"));
    assertTrue(Thread.currentThread().isInterrupted());
  }

  @Test
  @DisplayName("a recent-news probe filters on published_at and needs its own, higher bar")
  void recentProbe() {
    stubEmbedding();
    stubTopScore(0.66f);
    final java.time.Instant since = java.time.Instant.parse("2026-11-23T00:00:00Z");

    assertTrue(probe(0.60).hasRecentDocuments("this week's Java news", since));

    final ArgumentCaptor<SearchPoints> req = ArgumentCaptor.forClass(SearchPoints.class);
    verify(qdrantClient).searchAsync(req.capture());
    assertEquals(
        net.blantz.rag.RagContract.PUBLISHED_AT,
        req.getValue().getFilter().getMust(0).getField().getKey());
    assertEquals(
        since.getEpochSecond(),
        req.getValue().getFilter().getMust(0).getField().getDatetimeRange().getGte().getSeconds());
  }

  @Test
  @DisplayName("a recent-news probe below its bar, or turned off, is no match")
  void recentProbeBelowBarOrOff() {
    stubEmbedding();
    stubTopScore(0.64f);
    final java.time.Instant since = java.time.Instant.parse("2026-11-23T00:00:00Z");
    assertFalse(probe(0.60).hasRecentDocuments("this week's Java news", since));

    final QdrantConfig config = new QdrantConfig();
    config.setCollection("documents_v2");
    assertFalse(
        new RagProbe(qdrantClient, embeddingModel, config, 0.60, 0)
            .hasRecentDocuments("this week's Java news", since));
  }

  @Test
  @DisplayName("exactly at the bar is a match; each probe logs its score, verdict and time")
  void exactBarAndLog() {
    stubEmbedding();
    stubTopScore(0.5f);
    final java.time.Instant since = java.time.Instant.parse("2026-11-23T00:00:00Z");
    try (LogCapture logs = new LogCapture(RagProbe.class)) {
      assertTrue(probe(0.5).hasRelevantDocuments("What is IDIC?"));
      assertFalse(probe(0.5).hasRecentDocuments("news", since));
      final List<String> lines = logs.messages();
      assertEquals(2, lines.size());
      assertTrue(
          lines.get(0).matches("RagProbe: top score 0[.,]5000 >= 0.5 → match in \\d{1,4}ms"),
          lines.get(0));
      assertTrue(
          lines
              .get(1)
              .matches(
                  "RagProbe: top score since 2026-11-23T00:00:00Z 0[.,]5000 < 0.65 → no match in"
                      + " \\d{1,4}ms"),
          lines.get(1));
    }
  }
}
