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

import static io.qdrant.client.ValueFactory.value;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.common.util.concurrent.Futures;
import io.qdrant.client.PointIdFactory;
import io.qdrant.client.QdrantClient;
import io.qdrant.client.grpc.Collections.CollectionConfig;
import io.qdrant.client.grpc.Collections.CollectionInfo;
import io.qdrant.client.grpc.Collections.CollectionParams;
import io.qdrant.client.grpc.Collections.CreateCollection;
import io.qdrant.client.grpc.Collections.Distance;
import io.qdrant.client.grpc.Collections.PayloadSchemaType;
import io.qdrant.client.grpc.Collections.VectorParams;
import io.qdrant.client.grpc.Collections.VectorsConfig;
import io.qdrant.client.grpc.Common.Filter;
import io.qdrant.client.grpc.Points.PointStruct;
import io.qdrant.client.grpc.Points.RetrievedPoint;
import io.qdrant.client.grpc.Points.ScoredPoint;
import io.qdrant.client.grpc.Points.ScrollPoints;
import io.qdrant.client.grpc.Points.ScrollResponse;
import io.qdrant.client.grpc.Points.SearchPoints;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

@DisplayName("CodeIndexStore")
class CodeIndexStoreTest {

  private final QdrantClient client = mock(QdrantClient.class);
  private final CodeIndexStore store = new CodeIndexStore(client, new CodeSearchProperties());

  private static CollectionInfo info(final int size) {
    return CollectionInfo.newBuilder()
        .setConfig(
            CollectionConfig.newBuilder()
                .setParams(
                    CollectionParams.newBuilder()
                        .setVectorsConfig(
                            VectorsConfig.newBuilder()
                                .setParams(
                                    VectorParams.newBuilder()
                                        .setSize(size)
                                        .setDistance(Distance.Cosine)))))
        .build();
  }

  private void stubIndexes() {
    when(client.createPayloadIndexAsync(
            eq("code_v1"),
            any(),
            any(PayloadSchemaType.class),
            isNull(),
            eq(true),
            isNull(),
            isNull()))
        .thenReturn(Futures.immediateFuture(null));
  }

  @Test
  @DisplayName("ensureCollection creates a missing collection and the repo/path/test indexes")
  void createsCollection() throws Exception {
    when(client.collectionExistsAsync("code_v1")).thenReturn(Futures.immediateFuture(false));
    when(client.createCollectionAsync(any(CreateCollection.class)))
        .thenReturn(Futures.immediateFuture(null));
    stubIndexes();
    store.ensureCollection(384);
    final ArgumentCaptor<CreateCollection> create = ArgumentCaptor.forClass(CreateCollection.class);
    verify(client).createCollectionAsync(create.capture());
    assertEquals(384, create.getValue().getVectorsConfig().getParams().getSize());
    verify(client)
        .createPayloadIndexAsync(
            "code_v1", "repo", PayloadSchemaType.Keyword, null, true, null, null);
    verify(client)
        .createPayloadIndexAsync(
            "code_v1", "path", PayloadSchemaType.Keyword, null, true, null, null);
    verify(client)
        .createPayloadIndexAsync("code_v1", "test", PayloadSchemaType.Bool, null, true, null, null);
    assertEquals("code_v1", store.collection());
  }

  @Test
  @DisplayName(
      "ensureCollection checks an existing collection: a mismatch is logged as an error, no more")
  void existingCollection() throws Exception {
    when(client.collectionExistsAsync("code_v1")).thenReturn(Futures.immediateFuture(true));
    when(client.getCollectionInfoAsync("code_v1"))
        .thenReturn(Futures.immediateFuture(info(384)), Futures.immediateFuture(info(768)));
    stubIndexes();
    try (CodeLogCapture logs = new CodeLogCapture(CodeIndexStore.class)) {
      store.ensureCollection(384);
      assertEquals(0, logs.events("Code search: collection").size(), "it matches the model");
      store.ensureCollection(384);
      assertEquals(1, logs.events("Code search: collection").size(), "768 dims, 384 wanted");
    }
    verify(client, never()).createCollectionAsync(any(CreateCollection.class));
  }

  private static RetrievedPoint point(final String repo, final String path, final String hash) {
    final RetrievedPoint.Builder p = RetrievedPoint.newBuilder();
    if (repo != null) p.putPayload("repo", value(repo));
    if (path != null) p.putPayload("path", value(path));
    if (hash != null) p.putPayload("doc_hash", value(hash));
    return p.build();
  }

  @Test
  @DisplayName(
      "fileHashes scrolls every page and groups hashes by repo; a point missing its repo, path or"
          + " hash is skipped")
  void fileHashes() throws Exception {
    final ScrollResponse page1 =
        ScrollResponse.newBuilder()
            .addResult(point("r1", "A.java", "h1"))
            .addResult(point("r1", "A.java", "h1"))
            .addResult(point(null, "X.java", "hx"))
            .addResult(point("r1", "Y.java", null))
            .addResult(point("r1", null, "h"))
            .setNextPageOffset(PointIdFactory.id(UUID.randomUUID()))
            .build();
    final ScrollResponse page2 =
        ScrollResponse.newBuilder().addResult(point("r2", "B.py", "h2")).build();
    when(client.scrollAsync(any(ScrollPoints.class)))
        .thenReturn(Futures.immediateFuture(page1), Futures.immediateFuture(page2));
    assertEquals(
        Map.of("r1", Map.of("A.java", "h1"), "r2", Map.of("B.py", "h2")), store.fileHashes());
  }

  @Test
  @DisplayName("chunks scrolls every page with the whole payload")
  void chunks() throws Exception {
    final ScrollResponse page1 =
        ScrollResponse.newBuilder()
            .addResult(point("r1", "A.java", "h1"))
            .setNextPageOffset(PointIdFactory.id(UUID.randomUUID()))
            .build();
    final ScrollResponse page2 =
        ScrollResponse.newBuilder().addResult(point("r2", "B.py", "h2")).build();
    when(client.scrollAsync(any(ScrollPoints.class)))
        .thenReturn(Futures.immediateFuture(page1), Futures.immediateFuture(page2));
    assertEquals(
        List.of("A.java", "B.py"),
        store.chunks().stream().map(p -> p.getPayloadMap().get("path").getStringValue()).toList());
  }

  @Test
  @DisplayName("replaceFile upserts, then deletes the file's other points; none means delete only")
  void replaceFile() throws Exception {
    when(client.deleteAsync(eq("code_v1"), any(Filter.class)))
        .thenReturn(Futures.immediateFuture(null));
    when(client.upsertAsync(eq("code_v1"), anyList())).thenReturn(Futures.immediateFuture(null));
    store.replaceFile("r", "A.java", List.of(PointStruct.getDefaultInstance()));
    store.replaceFile("r", "B.java", List.of());
    store.deleteRepo("gone");
    final ArgumentCaptor<Filter> filters = ArgumentCaptor.forClass(Filter.class);
    verify(client, org.mockito.Mockito.times(3)).deleteAsync(eq("code_v1"), filters.capture());
    assertEquals(2, filters.getAllValues().get(0).getMustCount());
    assertEquals(1, filters.getAllValues().get(0).getMustNotCount(), "keeps the new points");
    assertEquals(0, filters.getAllValues().get(1).getMustNotCount());
    assertEquals(1, filters.getAllValues().get(2).getMustCount());
    final org.mockito.InOrder order = org.mockito.Mockito.inOrder(client);
    order.verify(client).upsertAsync(eq("code_v1"), anyList());
    order
        .verify(client, org.mockito.Mockito.calls(1))
        .deleteAsync(eq("code_v1"), any(Filter.class));
  }

  @Test
  @DisplayName("search filters by repo and excludes tests unless asked")
  void search() throws Exception {
    when(client.searchAsync(any(SearchPoints.class)))
        .thenReturn(Futures.immediateFuture(List.of(ScoredPoint.getDefaultInstance())));
    assertEquals(1, store.search(new float[] {1f, 2f}, 5, 0.3, "r", false).size());
    store.search(new float[] {1f}, 2, 0.1, null, true);
    final ArgumentCaptor<SearchPoints> req = ArgumentCaptor.forClass(SearchPoints.class);
    verify(client, org.mockito.Mockito.times(2)).searchAsync(req.capture());
    final SearchPoints first = req.getAllValues().get(0);
    assertEquals(5, first.getLimit());
    assertEquals(1, first.getFilter().getMustCount());
    assertEquals(1, first.getFilter().getMustNotCount());
    assertEquals(2, first.getVectorCount());
    final SearchPoints second = req.getAllValues().get(1);
    assertTrue(second.getFilter().getMustList().isEmpty());
    assertTrue(second.getFilter().getMustNotList().isEmpty());
  }
}
