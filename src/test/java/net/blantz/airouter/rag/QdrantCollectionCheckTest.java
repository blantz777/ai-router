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

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.SettableFuture;
import dev.langchain4j.model.embedding.onnx.allminilml6v2.AllMiniLmL6V2EmbeddingModel;
import io.qdrant.client.QdrantClient;
import io.qdrant.client.grpc.Collections.CollectionConfig;
import io.qdrant.client.grpc.Collections.CollectionInfo;
import io.qdrant.client.grpc.Collections.CollectionParams;
import io.qdrant.client.grpc.Collections.Distance;
import io.qdrant.client.grpc.Collections.VectorParams;
import io.qdrant.client.grpc.Collections.VectorsConfig;
import java.util.List;
import net.blantz.airouter.config.QdrantConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
@DisplayName("QdrantCollectionCheck")
class QdrantCollectionCheckTest {

  @Mock private QdrantClient qdrantClient;
  @Mock private AllMiniLmL6V2EmbeddingModel embeddingModel;

  private QdrantCollectionCheck check;

  @BeforeEach
  void setUp() {
    final QdrantConfig config = new QdrantConfig();
    config.setCollection("documents_v2");
    check = new QdrantCollectionCheck(qdrantClient, embeddingModel, config);
  }

  private static CollectionInfo info(final VectorsConfig vectors) {
    return CollectionInfo.newBuilder()
        .setConfig(
            CollectionConfig.newBuilder()
                .setParams(CollectionParams.newBuilder().setVectorsConfig(vectors)))
        .build();
  }

  private static CollectionInfo unnamed(final long size, final Distance distance) {
    return info(
        VectorsConfig.newBuilder()
            .setParams(VectorParams.newBuilder().setSize(size).setDistance(distance))
            .build());
  }

  // mismatch() itself is tested in rag-common (CollectionCheckTest).

  // ── verify ────────────────────────────────────────────────────────────────

  @Test
  @DisplayName("verify reads the configured collection and accepts a matching one")
  void verifyMatch() {
    when(embeddingModel.dimension()).thenReturn(384);
    when(qdrantClient.getCollectionInfoAsync("documents_v2"))
        .thenReturn(Futures.immediateFuture(unnamed(384, Distance.Cosine)));
    when(qdrantClient.listAliasesAsync()).thenReturn(Futures.immediateFuture(List.of()));
    assertDoesNotThrow(check::verify);
    verify(qdrantClient).getCollectionInfoAsync("documents_v2");
  }

  @Test
  @DisplayName("verify names the collection an alias points at (rag-common#1)")
  void verifyAlias() {
    when(embeddingModel.dimension()).thenReturn(384);
    when(qdrantClient.getCollectionInfoAsync("documents_v2"))
        .thenReturn(Futures.immediateFuture(unnamed(384, Distance.Cosine)));
    when(qdrantClient.listAliasesAsync())
        .thenReturn(
            Futures.immediateFuture(
                List.of(
                    io.qdrant.client.grpc.Collections.AliasDescription.newBuilder()
                        .setAliasName("documents_v2")
                        .setCollectionName("documents_minilm_v1")
                        .build())));
    assertDoesNotThrow(check::verify);
    verify(qdrantClient).listAliasesAsync();
  }

  @Test
  @DisplayName("verify logs a mismatching collection without throwing")
  void verifyMismatch() {
    when(embeddingModel.dimension()).thenReturn(384);
    when(qdrantClient.getCollectionInfoAsync("documents_v2"))
        .thenReturn(Futures.immediateFuture(unnamed(768, Distance.Euclid)));
    assertDoesNotThrow(check::verify);
    verify(embeddingModel).dimension();
  }

  @Test
  @DisplayName("verify swallows a Qdrant failure")
  void verifyFailure() {
    when(qdrantClient.getCollectionInfoAsync("documents_v2"))
        .thenReturn(Futures.immediateFailedFuture(new RuntimeException("qdrant down")));
    assertDoesNotThrow(check::verify);
  }

  @Test
  @DisplayName("verify restores the interrupt flag when interrupted")
  void verifyInterrupted() throws Exception {
    // A pending future's get() throws InterruptedException at once on an interrupted thread
    // (and clears the flag), so verify must set it again.
    when(qdrantClient.getCollectionInfoAsync("documents_v2"))
        .thenReturn(SettableFuture.<CollectionInfo>create());
    Thread.currentThread().interrupt();

    check.verify();

    // Thread.interrupted() also clears the flag so later tests aren't affected.
    assertAll(() -> assertTrue(Thread.interrupted()));
  }

  @Test
  @DisplayName("verify logs a match (naming an alias's collection) or the mismatch")
  void verifyLogs() {
    when(embeddingModel.dimension()).thenReturn(384);
    when(qdrantClient.getCollectionInfoAsync("documents_v2"))
        .thenReturn(
            Futures.immediateFuture(unnamed(384, Distance.Cosine)),
            Futures.immediateFuture(unnamed(384, Distance.Cosine)),
            Futures.immediateFuture(unnamed(768, Distance.Cosine)));
    when(qdrantClient.listAliasesAsync())
        .thenReturn(
            Futures.immediateFuture(
                List.of(
                    io.qdrant.client.grpc.Collections.AliasDescription.newBuilder()
                        .setAliasName("documents_v2")
                        .setCollectionName("documents_minilm_v1")
                        .build())),
            Futures.immediateFuture(List.of()));
    try (LogCapture logs = new LogCapture(QdrantCollectionCheck.class)) {
      check.verify();
      check.verify();
      check.verify();
      final List<String> lines = logs.messages();
      org.junit.jupiter.api.Assertions.assertEquals(3, lines.size());
      org.junit.jupiter.api.Assertions.assertEquals(
          "Qdrant: collection 'documents_v2' (alias of 'documents_minilm_v1') matches the"
              + " embedding model",
          lines.get(0));
      org.junit.jupiter.api.Assertions.assertEquals(
          "Qdrant: collection 'documents_v2' matches the embedding model", lines.get(1));
      assertTrue(
          lines.get(2).startsWith("Qdrant: collection 'documents_v2' does not match"),
          lines.get(2));
    }
  }
}
