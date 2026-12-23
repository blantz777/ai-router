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
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.qdrant.client.grpc.Points.PointStruct;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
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
  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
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
    Metrics.addRegistry(registry);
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
    Metrics.removeRegistry(registry);
  }

  /** How many runs of repo {@code r} were counted with this outcome. */
  private double reindexed(final String outcome) {
    final var counter =
        registry
            .find("router.codesearch.reindex")
            .tag("repo", "r")
            .tag("outcome", outcome)
            .counter();
    return counter == null ? 0 : counter.count();
  }

  private Map<String, String> writtenHashes() throws Exception {
    final Map<String, String> hashes = new java.util.HashMap<>();
    for (final var e : written().entrySet()) {
      // A removed file is written as no points: it has no hash.
      if (e.getValue().isEmpty()) continue;
      hashes.put(e.getKey(), e.getValue().get(0).getPayloadMap().get("doc_hash").getStringValue());
    }
    return hashes;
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
    final Map<String, String> hashes = writtenHashes();
    hashes.put("Old.java", "stale");
    when(store.fileHashes()).thenReturn(Map.of("r", hashes, "gone", Map.of("X.java", "h")));
    final int before = embedCalls.get();
    indexer.run();
    assertEquals(before, embedCalls.get(), "nothing re-embedded");
    verify(store).replaceFile("r", "Old.java", List.of());
    verify(store).deleteRepo("gone");
    verify(store, never()).deleteRepo("r");
    assertEquals(new CodeIndexer.RepoStatus(3, 0, 1, 0), indexer.status().repos().get("r"));
    final long millis = indexer.status().lastMillis();
    assertTrue(millis >= 0 && millis < 60_000, "the run's time, in ms: " + millis);
  }

  @Test
  @DisplayName("a file of exactly max-file-bytes is indexed; an unreadable one is skipped")
  void fileSizeLimitIsInclusiveAndUnreadableFilesAreSkipped() throws Exception {
    props.setMaxFileBytes(Files.size(repo.resolve("A.java")));
    final Path locked = Files.writeString(repo.resolve("L.java"), "class L {}");
    Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("---------"));
    indexer = indexer(r -> List.of("A.java", "L.java"));
    try {
      indexer.run();
    } finally {
      Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("rw-------"));
    }
    verify(store).replaceFile(eq("r"), eq("A.java"), anyList());
    verify(store, never()).replaceFile(anyString(), eq("L.java"), anyList());
    assertEquals(1, indexer.status().repos().get("r").files());
  }

  @Test
  @DisplayName("each repo's run is counted as ok, or error when its files can't be listed")
  void eachReposRunIsCounted() throws Exception {
    indexer.run();
    assertEquals(1, reindexed("ok"));
    assertEquals(0, reindexed("error"));
    indexer =
        indexer(
            r -> {
              throw new IOException("no git");
            });
    indexer.run();
    assertEquals(1, reindexed("error"));
    assertEquals(1, reindexed("ok"));
  }

  @Test
  @DisplayName("a run logs its totals only when it changed something")
  void aRunThatChangedNothingLogsNoTotals() throws Exception {
    try (CodeLogCapture logs = new CodeLogCapture(CodeIndexer.class)) {
      when(store.fileHashes()).thenReturn(Map.of("r", Map.of("A.java", "stale", "Old.java", "h")));
      indexer.run();
      final var totals = logs.events("Code search: {} repos");
      assertEquals(1, totals.size());
      final Object[] args = totals.get(0).getArgumentArray();
      assertEquals(3L, ((Number) args[1]).longValue(), "files re-embedded");
      assertEquals(1L, ((Number) args[2]).longValue(), "files removed");
      final Map<String, String> current = writtenHashes();
      when(store.fileHashes()).thenReturn(Map.of("r", current));
      indexer.run();
      assertEquals(1, logs.events("Code search: {} repos").size(), "no second line");
    }
  }

  @Test
  @DisplayName("a run that re-embedded one file and removed one still logs its totals")
  void aRunWithAsManyChangesAsRemovalsLogsItsTotals() throws Exception {
    indexer = indexer(r -> List.of("A.java"));
    try (CodeLogCapture logs = new CodeLogCapture(CodeIndexer.class)) {
      when(store.fileHashes()).thenReturn(Map.of("r", Map.of("A.java", "stale", "Old.java", "h")));
      indexer.run();
      final var totals = logs.events("Code search: {} repos");
      assertEquals(1, totals.size());
      final Object[] args = totals.get(0).getArgumentArray();
      assertEquals(1L, ((Number) args[1]).longValue(), "files re-embedded");
      assertEquals(1L, ((Number) args[2]).longValue(), "files removed");
    }
  }

  @Test
  @DisplayName("the keyword index is rebuilt after the first run and after runs that changed files")
  void keywordRebuild() throws Exception {
    final CodeKeywordIndex keywords = org.mockito.Mockito.mock(CodeKeywordIndex.class);
    indexer.setKeywordIndex(keywords);
    indexer.run();
    verify(keywords).rebuild();
    // Nothing changed, but the index was never built (a restart): rebuilt.
    final Map<String, String> hashes = writtenHashes();
    when(store.fileHashes()).thenReturn(Map.of("r", hashes));
    when(keywords.loaded()).thenReturn(false);
    indexer.run();
    verify(keywords, org.mockito.Mockito.times(2)).rebuild();
    // Nothing changed and it is built: left alone.
    when(keywords.loaded()).thenReturn(true);
    indexer.run();
    verify(keywords, org.mockito.Mockito.times(2)).rebuild();
    // Built, and one file changed while another went: as many changes as removals is still a
    // change.
    hashes.put("A.java", "stale");
    hashes.put("Old.java", "h");
    indexer.run();
    assertEquals(new CodeIndexer.RepoStatus(3, 1, 1, 3), indexer.status().repos().get("r"));
    verify(keywords, org.mockito.Mockito.times(3)).rebuild();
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
  @DisplayName("runs happen on a daemon thread, so the indexer never keeps the JVM alive")
  void runsHappenOnADaemonThread() throws Exception {
    final CompletableFuture<Boolean> daemon = new CompletableFuture<>();
    indexer =
        indexer(
            r -> {
              daemon.complete(Thread.currentThread().isDaemon());
              return List.of();
            });
    indexer.requestRun();
    assertTrue(daemon.get(10, TimeUnit.SECONDS));
  }

  @Test
  @DisplayName("start logs the interval in minutes and the first delay in seconds")
  void startSaysWhenItWillRun() {
    props.setInitialDelay(Duration.ofSeconds(300));
    props.setSweepInterval(Duration.ofMinutes(2));
    try (CodeLogCapture logs = new CodeLogCapture(CodeIndexer.class)) {
      indexer.start();
      final Object[] args = logs.events("Code search: indexing").get(0).getArgumentArray();
      assertEquals(2L, ((Number) args[2]).longValue(), "minutes between runs");
      assertEquals(300L, ((Number) args[3]).longValue(), "seconds to the first run");
    }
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
  @DisplayName("gitFiles lists tracked files only (Ai-router#24), none at first; a non-repo fails")
  void gitFiles() throws Exception {
    final Path dir = root.resolve("g");
    Files.createDirectories(dir);
    assertEquals(0, new ProcessBuilder("git", "init", "-q", dir.toString()).start().waitFor());
    assertEquals(List.of(), CodeIndexer.gitFiles(dir), "nothing tracked yet");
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
  @DisplayName("a listing command that hangs is killed at the timeout and reported (Ai-router#47)")
  void aHungListingIsKilledAtTheTimeout() throws Exception {
    final Path pidFile = root.resolve("hung.pid");
    final ProcessBuilder hung =
        new ProcessBuilder("sh", "-c", "echo $$ > '" + pidFile + "'; exec sleep 30");
    final long began = System.nanoTime();
    final IOException e = assertThrows(IOException.class, () -> CodeIndexer.listed(hung, 300));
    assertEquals("git ls-files timed out", e.getMessage());
    assertTrue(
        Duration.ofNanos(System.nanoTime() - began).toSeconds() < 20,
        "gave up at the timeout, not when the command ended");
    final long pid = Long.parseLong(Files.readString(pidFile).strip());
    final ProcessHandle left = ProcessHandle.of(pid).orElse(null);
    if (left != null) {
      left.onExit().get(10, TimeUnit.SECONDS);
      assertFalse(left.isAlive(), "the hung command was killed");
    }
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
