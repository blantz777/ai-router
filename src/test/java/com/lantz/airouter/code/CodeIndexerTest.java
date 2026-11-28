package com.lantz.airouter.code;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.output.Response;
import io.qdrant.client.grpc.Points.PointStruct;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

@DisplayName("CodeIndexer")
class CodeIndexerTest {

  @TempDir Path root;

  private final CodeIndexStore store = mock(CodeIndexStore.class);
  private final AtomicInteger embedCalls = new AtomicInteger();
  private final List<String> embedded = new ArrayList<>();
  private final EmbeddingModel model =
      new EmbeddingModel() {
        @Override
        public Response<List<Embedding>> embedAll(final List<TextSegment> segments) {
          embedCalls.incrementAndGet();
          segments.forEach(s -> embedded.add(s.text()));
          return Response.from(
              segments.stream().map(s -> Embedding.from(new float[] {1f, 0f})).toList());
        }

        @Override
        public int dimension() {
          return 384;
        }
      };

  private CodeSearchProperties props;
  private Path repo;
  private CodeIndexer indexer;

  @BeforeEach
  void setUp() throws Exception {
    props = new CodeSearchProperties();
    props.setRoots(List.of(root.toString()));
    props.setExcludeDirs(List.of("build"));
    props.setMaxFileBytes(1000);
    repo = root.resolve("r");
    Files.createDirectories(repo.resolve(".git"));
    Files.createDirectories(repo.resolve("src/test"));
    Files.createDirectories(repo.resolve("build"));
    Files.writeString(repo.resolve("A.java"), "class A {\n  void a() {}\n  void b() {}\n}\n");
    Files.writeString(repo.resolve("notes.md"), "# Notes\ntext\n");
    Files.writeString(repo.resolve("src/test/ATest.java"), "class ATest {}\n");
    Files.writeString(repo.resolve("build/Gen.java"), "class Gen {}\n");
    Files.writeString(repo.resolve("image.png"), "x");
    Files.writeString(repo.resolve("Big.java"), "x".repeat(2000));
    Files.write(repo.resolve("Bin.java"), new byte[] {'a', 0, 'b'});
    when(store.collection()).thenReturn("code_v1");
    when(store.fileHashes()).thenReturn(Map.of());
    indexer = indexer(r -> lister());
  }

  @AfterEach
  void tearDown() {
    indexer.stop();
    Thread.interrupted();
  }

  private static List<String> lister() {
    return List.of(
        "A.java",
        "notes.md",
        "src/test/ATest.java",
        "build/Gen.java",
        "image.png",
        "Big.java",
        "Bin.java",
        "Deleted.java");
  }

  private CodeIndexer indexer(final CodeIndexer.FileLister lister) {
    return new CodeIndexer(props, new CodeRepos(props), store, model, lister);
  }

  @SuppressWarnings("unchecked")
  private Map<String, List<PointStruct>> written() throws Exception {
    final ArgumentCaptor<String> paths = ArgumentCaptor.forClass(String.class);
    final ArgumentCaptor<List<PointStruct>> points = ArgumentCaptor.forClass(List.class);
    verify(store, org.mockito.Mockito.atLeast(0))
        .replaceFile(eq("r"), paths.capture(), points.capture());
    final Map<String, List<PointStruct>> out = new java.util.LinkedHashMap<>();
    for (int i = 0; i < paths.getAllValues().size(); i++) {
      out.put(paths.getAllValues().get(i), points.getAllValues().get(i));
    }
    return out;
  }

  @Test
  @DisplayName("first run: creates the collection, indexes code files, skips the rest")
  void firstRun() throws Exception {
    indexer.run();
    verify(store).ensureCollection(384);
    final Map<String, List<PointStruct>> written = written();
    assertEquals(
        List.of("A.java", "notes.md", "src/test/ATest.java"), List.copyOf(written.keySet()));
    final List<PointStruct> a = written.get("A.java");
    assertEquals(3, a.size(), "type + two methods");
    final var payload = a.get(1).getPayloadMap();
    assertEquals("r", payload.get("repo").getStringValue());
    assertEquals("A.a()", payload.get("symbol").getStringValue());
    assertEquals("method", payload.get("kind").getStringValue());
    assertEquals("java", payload.get("language").getStringValue());
    assertEquals(2, payload.get("start_line").getIntegerValue());
    assertFalse(payload.get("test").getBoolValue());
    assertTrue(
        written.get("src/test/ATest.java").get(0).getPayloadMap().get("test").getBoolValue());
    assertEquals(64, payload.get("doc_hash").getStringValue().length());
    assertTrue(embedded.get(0).startsWith("r/A.java — A\n"));
    final CodeIndexer.Status status = indexer.status();
    assertEquals(new CodeIndexer.RepoStatus(3, 3, 0, 5), status.repos().get("r"));
    assertEquals("", status.lastError());
    assertNotNull(status.lastStart());
    assertFalse(status.running());
    assertEquals("code_v1", status.collection());
    indexer.run();
    verify(store).ensureCollection(384);
  }

  @Test
  @DisplayName("unchanged files are skipped; vanished files and repos are deleted")
  void incremental() throws Exception {
    indexer.run();
    final Map<String, String> hashes = new java.util.HashMap<>();
    for (final var e : written().entrySet()) {
      hashes.put(e.getKey(), e.getValue().get(0).getPayloadMap().get("doc_hash").getStringValue());
    }
    hashes.put("Old.java", "stale");
    when(store.fileHashes()).thenReturn(Map.of("r", hashes, "gone", Map.of("X.java", "h")));
    final int before = embedCalls.get();
    indexer.run();
    assertEquals(before, embedCalls.get(), "nothing re-embedded");
    verify(store).replaceFile("r", "Old.java", List.of());
    verify(store).deleteRepo("gone");
    assertEquals(new CodeIndexer.RepoStatus(3, 0, 1, 0), indexer.status().repos().get("r"));
  }

  @Test
  @DisplayName("the keyword index is rebuilt after the first run and after runs that changed files")
  void keywordRebuild() throws Exception {
    final CodeKeywordIndex keywords = org.mockito.Mockito.mock(CodeKeywordIndex.class);
    indexer.setKeywordIndex(keywords);
    indexer.run();
    verify(keywords).rebuild();
    // Nothing changed, but the index was never built (a restart): rebuilt.
    final Map<String, String> hashes = new java.util.HashMap<>();
    for (final var e : written().entrySet()) {
      hashes.put(e.getKey(), e.getValue().get(0).getPayloadMap().get("doc_hash").getStringValue());
    }
    when(store.fileHashes()).thenReturn(Map.of("r", hashes));
    when(keywords.loaded()).thenReturn(false);
    indexer.run();
    verify(keywords, org.mockito.Mockito.times(2)).rebuild();
    // Nothing changed and it is built: left alone.
    when(keywords.loaded()).thenReturn(true);
    indexer.run();
    verify(keywords, org.mockito.Mockito.times(2)).rebuild();
  }

  @Test
  @DisplayName("embedding is batched by embed-batch")
  void batching() throws Exception {
    props.setEmbedBatch(1);
    indexer.run();
    assertEquals(5, embedCalls.get());
  }

  @Test
  @DisplayName("a repo whose files cannot be listed keeps its points")
  void listingFails() throws Exception {
    when(store.fileHashes()).thenReturn(Map.of("r", Map.of("A.java", "h")));
    final CodeIndexer failing =
        indexer(
            r -> {
              throw new IOException("no git");
            });
    failing.run();
    verify(store, never()).replaceFile(anyString(), anyString(), anyList());
    assertEquals(new CodeIndexer.RepoStatus(1, 0, 0, 0), failing.status().repos().get("r"));
  }

  @Test
  @DisplayName("runQuietly records a failed run; an interrupt is kept")
  void quietFailures() throws Exception {
    when(store.fileHashes()).thenThrow(new ExecutionException(new IOException("qdrant down")));
    indexer.runQuietly();
    assertTrue(indexer.status().lastError().contains("qdrant down"));
    assertFalse(indexer.status().running());
    final CodeIndexStore interrupted = mock(CodeIndexStore.class);
    doThrow(new InterruptedException()).when(interrupted).ensureCollection(384);
    new CodeIndexer(props, new CodeRepos(props), interrupted, model, r -> List.of()).runQuietly();
    assertTrue(Thread.interrupted());
  }

  @Test
  @DisplayName("start schedules runs; requestRun queues one")
  void scheduling() throws Exception {
    props.setInitialDelay(Duration.ZERO);
    indexer.start();
    verify(store, timeout(5000)).ensureCollection(384);
    indexer.requestRun();
    verify(store, timeout(5000).times(2)).fileHashes();
  }

  @Test
  @DisplayName("isTest recognizes test sources")
  void isTest() {
    assertTrue(CodeIndexer.isTest("src/test/java/A.java"));
    assertTrue(CodeIndexer.isTest("tests/x.py"));
    assertTrue(CodeIndexer.isTest("scripts/test_convert.py"));
    assertTrue(CodeIndexer.isTest("a/b_test.py"));
    assertTrue(CodeIndexer.isTest("FooTest.java"));
    assertTrue(CodeIndexer.isTest("web/app.spec.ts"));
    assertFalse(CodeIndexer.isTest("src/main/java/Testing.java"));
    assertFalse(CodeIndexer.isTest("contest/a.py"));
  }

  @Test
  @DisplayName("gitFiles lists tracked files only (Ai-router#24); a non-repo fails")
  void gitFiles() throws Exception {
    final Path dir = root.resolve("g");
    Files.createDirectories(dir);
    assertEquals(0, new ProcessBuilder("git", "init", "-q", dir.toString()).start().waitFor());
    Files.writeString(dir.resolve("a.py"), "x");
    Files.writeString(dir.resolve("scratch.py"), "x");
    assertEquals(
        0, new ProcessBuilder("git", "-C", dir.toString(), "add", "a.py").start().waitFor());
    final List<String> files = CodeIndexer.gitFiles(dir);
    assertTrue(files.contains("a.py"));
    assertFalse(files.contains("scratch.py"));
    final Path plain = Files.createDirectories(root.resolve("plain"));
    assertThrows(IOException.class, () -> CodeIndexer.gitFiles(plain));
  }

  @Test
  @DisplayName("embedded text: location, summary when there is one, then the code")
  void embeddedText() {
    final CodeChunk chunk = new CodeChunk("A.a()", "method", 2, 3, "void a() {}");
    assertEquals(
        "r/A.java — A.a()\nDoes a.\nvoid a() {}",
        CodeIndexer.embeddedText("r", "A.java", chunk, "Does a."));
    assertEquals(
        "r/A.java — A.a()\nvoid a() {}", CodeIndexer.embeddedText("r", "A.java", chunk, ""));
  }
}
