package com.lantz.airouter.code;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.spi.ILoggingEvent;
import com.google.common.util.concurrent.Futures;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.rag.query.Query;
import io.qdrant.client.QdrantClient;
import io.qdrant.client.grpc.Collections.CollectionConfig;
import io.qdrant.client.grpc.Collections.CollectionInfo;
import io.qdrant.client.grpc.Collections.CollectionParams;
import io.qdrant.client.grpc.Collections.Distance;
import io.qdrant.client.grpc.Collections.PayloadSchemaType;
import io.qdrant.client.grpc.Collections.VectorParams;
import io.qdrant.client.grpc.Collections.VectorsConfig;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@DisplayName("code search logging")
class CodeLoggingMutationTest {

  @TempDir Path root;

  private static long arg(final ILoggingEvent event, final int i) {
    return ((Number) event.getArgumentArray()[i]).longValue();
  }

  private final EmbeddingModel model =
      new EmbeddingModel() {
        @Override
        public Response<List<Embedding>> embedAll(final List<TextSegment> segments) {
          return Response.from(
              segments.stream().map(s -> Embedding.from(new float[] {1f, 0f})).toList());
        }

        @Override
        public int dimension() {
          return 2;
        }
      };

  @Test
  @DisplayName("an index run logs its totals only when it changed something")
  void indexRunSummary() throws Exception {
    final CodeSearchProperties props = new CodeSearchProperties();
    props.setRoots(List.of(root.toString()));
    final Path repo = root.resolve("logrepo");
    Files.createDirectories(repo.resolve(".git"));
    Files.writeString(repo.resolve("A.java"), "class A {}");
    final CodeIndexStore store = mock(CodeIndexStore.class);
    final CodeIndexer indexer =
        new CodeIndexer(props, new CodeRepos(props), store, model, r -> List.of("A.java"));
    try (CodeLogCapture logs = new CodeLogCapture(CodeIndexer.class)) {
      // One file changed and one removed: logged.
      when(store.fileHashes())
          .thenReturn(Map.of("logrepo", Map.of("A.java", "stale", "Old.java", "h")));
      indexer.run();
      final List<ILoggingEvent> summary = logs.events("Code search: {} repos");
      assertEquals(1, summary.size());
      assertEquals(1, arg(summary.get(0), 1));
      assertEquals(1, arg(summary.get(0), 2));
      // Nothing changed: not logged.
      final String hash =
          new java.util.ArrayList<>(
                  org.mockito.Mockito.mockingDetails(store).getInvocations().stream()
                      .filter(i -> i.getMethod().getName().equals("replaceFile"))
                      .filter(i -> i.getArgument(1).equals("A.java"))
                      .toList())
              .get(0)
              .<List<io.qdrant.client.grpc.Points.PointStruct>>getArgument(2)
              .get(0)
              .getPayloadMap()
              .get("doc_hash")
              .getStringValue();
      when(store.fileHashes()).thenReturn(Map.of("logrepo", Map.of("A.java", hash)));
      indexer.run();
      assertEquals(1, logs.events("Code search: {} repos").size());
    } finally {
      indexer.stop();
    }
  }

  @Test
  @DisplayName("start logs the interval in minutes and the first delay in seconds")
  void startLog() {
    final CodeSearchProperties props = new CodeSearchProperties();
    props.setRoots(List.of());
    props.setInitialDelay(Duration.ofSeconds(300));
    props.setSweepInterval(Duration.ofMinutes(2));
    final CodeIndexStore store = mock(CodeIndexStore.class);
    final CodeIndexer indexer =
        new CodeIndexer(props, new CodeRepos(props), store, model, r -> List.of());
    try (CodeLogCapture logs = new CodeLogCapture(CodeIndexer.class)) {
      indexer.start();
      final ILoggingEvent event = logs.events("Code search: indexing").get(0);
      assertEquals(2, arg(event, 2));
      assertEquals(300, arg(event, 3));
    } finally {
      indexer.stop();
    }
  }

  @Test
  @DisplayName("the keyword rebuild logs a plausible time")
  void keywordRebuildTime() throws Exception {
    final CodeIndexStore store = mock(CodeIndexStore.class);
    when(store.chunks()).thenReturn(List.of());
    try (CodeLogCapture logs = new CodeLogCapture(CodeKeywordIndex.class)) {
      new CodeKeywordIndex(store).rebuild();
      final long millis = arg(logs.events("Code search: keyword index").get(0), 1);
      assertTrue(millis >= 0 && millis < 60_000, Long.toString(millis));
    }
  }

  @Test
  @DisplayName("code context logs its hits, and nothing when there are none")
  void contextLog() throws Exception {
    final CodeSearchService search = mock(CodeSearchService.class);
    when(search.contextSearch(anyString(), any(), anyInt(), anyDouble(), anyDouble(), anyDouble()))
        .thenReturn(List.of(CodeContextRetrieverTest.hit("")))
        .thenReturn(List.of());
    final CodeContextRetriever retriever =
        new CodeContextRetriever(search, new CodeSearchProperties());
    try (CodeLogCapture logs = new CodeLogCapture(CodeContextRetriever.class)) {
      retriever.retrieve(Query.from("a"));
      assertEquals(1, logs.events("Code context:").size());
      retriever.retrieve(Query.from("b"));
      assertEquals(1, logs.events("Code context:").size());
    }
  }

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

  @Test
  @DisplayName("a collection that doesn't match the model is logged as an error, a match isn't")
  void collectionMismatch() throws Exception {
    final QdrantClient client = mock(QdrantClient.class);
    when(client.collectionExistsAsync("code_v1")).thenReturn(Futures.immediateFuture(true));
    when(client.getCollectionInfoAsync("code_v1"))
        .thenReturn(Futures.immediateFuture(info(384)), Futures.immediateFuture(info(768)));
    when(client.createPayloadIndexAsync(
            any(), any(), any(PayloadSchemaType.class), any(), any(), any(), any()))
        .thenReturn(Futures.immediateFuture(null));
    final CodeIndexStore store = new CodeIndexStore(client, new CodeSearchProperties());
    try (CodeLogCapture logs = new CodeLogCapture(CodeIndexStore.class)) {
      store.ensureCollection(384);
      assertEquals(0, logs.events("Code search: collection").size());
      store.ensureCollection(384);
      assertEquals(1, logs.events("Code search: collection").size());
    }
  }
}
