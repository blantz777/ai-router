package com.lantz.airouter.code;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.output.Response;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@DisplayName("CodeIndexer (edge cases)")
class CodeIndexerMutationTest {

  @TempDir Path root;

  private final CodeIndexStore store = mock(CodeIndexStore.class);
  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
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

  private CodeSearchProperties props;
  private Path repo;
  private CodeIndexer indexer;

  @BeforeEach
  void setUp() throws Exception {
    Metrics.addRegistry(registry);
    props = new CodeSearchProperties();
    props.setRoots(List.of(root.toString()));
    props.setMaxFileBytes(10);
    repo = root.resolve("mutrepo");
    Files.createDirectories(repo.resolve(".git"));
    Files.writeString(repo.resolve("A.java"), "class A {}");
    when(store.collection()).thenReturn("code_v1");
    when(store.fileHashes()).thenReturn(Map.of());
  }

  @AfterEach
  void tearDown() {
    if (indexer != null) indexer.stop();
    Metrics.removeRegistry(registry);
  }

  private CodeIndexer indexer(final CodeIndexer.FileLister lister) {
    indexer = new CodeIndexer(props, new CodeRepos(props), store, model, lister);
    return indexer;
  }

  private double reindexed(final String outcome) {
    final var counter =
        registry
            .find("router.codesearch.reindex")
            .tag("repo", "mutrepo")
            .tag("outcome", outcome)
            .counter();
    return counter == null ? 0 : counter.count();
  }

  @Test
  @DisplayName("each repo's run is counted as ok, or error when its files can't be listed")
  void reindexMeter() throws Exception {
    indexer(r -> List.of("A.java")).run();
    assertEquals(1, reindexed("ok"));
    assertEquals(0, reindexed("error"));
    indexer.stop();
    indexer(
            r -> {
              throw new IOException("no git");
            })
        .run();
    assertEquals(1, reindexed("error"));
    assertEquals(1, reindexed("ok"));
  }

  @Test
  @DisplayName("a file of exactly max-file-bytes is indexed; an unreadable one is skipped")
  void fileLimits() throws Exception {
    final Path locked = Files.writeString(repo.resolve("L.java"), "class L {}");
    Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("---------"));
    try {
      indexer(r -> List.of("A.java", "L.java")).run();
    } finally {
      Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("rw-------"));
    }
    verify(store).replaceFile(eq("mutrepo"), eq("A.java"), anyList());
    verify(store, never()).replaceFile(anyString(), eq("L.java"), anyList());
    assertEquals(1, indexer.status().repos().get("mutrepo").files());
  }

  @Test
  @DisplayName("a repo still under the roots is never dropped; the run's time is recorded")
  void keepsPresentRepos() throws Exception {
    when(store.fileHashes()).thenReturn(Map.of("mutrepo", Map.of(), "gone", Map.of()));
    indexer(r -> List.of("A.java")).run();
    verify(store).deleteRepo("gone");
    verify(store, never()).deleteRepo("mutrepo");
    final long millis = indexer.status().lastMillis();
    assertTrue(millis >= 0 && millis < 60_000, Long.toString(millis));
  }

  @Test
  @DisplayName("a built keyword index is rebuilt when one file changed and one was removed")
  void rebuildOnChangeAndRemoval() throws Exception {
    final CodeKeywordIndex keywords = mock(CodeKeywordIndex.class);
    when(keywords.loaded()).thenReturn(true);
    when(store.fileHashes())
        .thenReturn(Map.of("mutrepo", Map.of("A.java", "stale", "Old.java", "h")));
    indexer(r -> List.of("A.java")).setKeywordIndex(keywords);
    indexer.run();
    assertEquals(new CodeIndexer.RepoStatus(1, 1, 1, 1), indexer.status().repos().get("mutrepo"));
    verify(keywords).rebuild();
  }

  @Test
  @DisplayName("runs happen on a daemon thread")
  void daemonThread() throws Exception {
    final CompletableFuture<Boolean> daemon = new CompletableFuture<>();
    indexer(
            r -> {
              daemon.complete(Thread.currentThread().isDaemon());
              return List.of();
            })
        .requestRun();
    assertTrue(daemon.get(10, TimeUnit.SECONDS));
  }

  @Test
  @DisplayName("gitFiles of a repo with no tracked files is empty")
  void gitFilesEmpty() throws Exception {
    final Path dir = root.resolve("emptygit");
    Files.createDirectories(dir);
    assertEquals(0, new ProcessBuilder("git", "init", "-q", dir.toString()).start().waitFor());
    assertEquals(List.of(), CodeIndexer.gitFiles(dir));
  }
}
