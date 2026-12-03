package com.lantz.airouter.code;

import static io.qdrant.client.ValueFactory.value;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.common.util.concurrent.Futures;
import io.qdrant.client.QdrantClient;
import io.qdrant.client.grpc.Points.RetrievedPoint;
import io.qdrant.client.grpc.Points.ScrollPoints;
import io.qdrant.client.grpc.Points.ScrollResponse;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("CodeIndexStore (edge cases)")
class CodeIndexStoreMutationTest {

  private final QdrantClient client = mock(QdrantClient.class);
  private final CodeIndexStore store = new CodeIndexStore(client, new CodeSearchProperties());

  @Test
  @DisplayName("fileHashes skips a point without a path")
  void noPath() throws Exception {
    final ScrollResponse page =
        ScrollResponse.newBuilder()
            .addResult(
                RetrievedPoint.newBuilder()
                    .putPayload("repo", value("r1"))
                    .putPayload("doc_hash", value("h"))
                    .build())
            .addResult(
                RetrievedPoint.newBuilder()
                    .putPayload("repo", value("r1"))
                    .putPayload("path", value("A.java"))
                    .putPayload("doc_hash", value("h1"))
                    .build())
            .build();
    when(client.scrollAsync(any(ScrollPoints.class))).thenReturn(Futures.immediateFuture(page));
    assertEquals(Map.of("r1", Map.of("A.java", "h1")), store.fileHashes());
  }
}
