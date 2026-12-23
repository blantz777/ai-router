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

import dev.langchain4j.model.embedding.EmbeddingModel;
import io.qdrant.client.PointIdFactory;
import io.qdrant.client.VectorsFactory;
import io.qdrant.client.grpc.JsonWithInt.Value;
import io.qdrant.client.grpc.Points.PointStruct;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import net.blantz.airouter.metrics.RouterMeters;
import net.blantz.rag.RagContract;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Keeps the code collection in step with the repos: on a timer ({@code
 * cluster.code-search.sweep-interval}) and on request ({@code POST /api/code/index}), it lists each
 * repo's tracked files with git (never untracked ones, which may be scratch or secrets:
 * Ai-router#24), re-embeds only the files whose content (or knowledge graph) changed, and drops
 * files and repos that are gone.
 *
 * <p>Each chunk is embedded as {@code repo/path — symbol}, the knowledge graph's summary (when the
 * repo has one), then the code: plain English summaries help MiniLM most, and still add a little
 * for Qwen3-Embedding (cluster-build#26). After a run that changed anything (and after the first),
 * the keyword index is rebuilt. Runs one at a time on its own thread.
 */
@Component
@ConditionalOnBooleanProperty(name = "cluster.code-search.enabled", matchIfMissing = true)
public class CodeIndexer {

  private static final Logger log = LoggerFactory.getLogger(CodeIndexer.class);

  /** Bump to re-embed everything after a change to the chunker or the embedded text. */
  static final String CHUNKER_VERSION = "2"; // 2: fields after methods (Ai-router#24)

  private static final Pattern TEST_FILE =
      Pattern.compile(
          "(?:^|/)(?:src/test|tests?)/|(?:^|/)test_[^/]*\\.py$|_test\\.py$|Tests?\\.java$"
              + "|\\.(?:test|spec)\\.[jt]sx?$");

  private static final long GIT_TIMEOUT_SECONDS = 60;

  /** Lists a repo's files (repo-relative paths). */
  @FunctionalInterface
  public interface FileLister {

    /**
     * Lists the files to consider.
     *
     * @param repo the repo folder
     * @return repo-relative paths
     * @throws IOException if listing fails
     * @throws InterruptedException if interrupted
     */
    List<String> list(Path repo) throws IOException, InterruptedException;
  }

  /**
   * One repo's state after the last run.
   *
   * @param files files indexed
   * @param changed files re-embedded in the last run
   * @param removed files dropped in the last run
   * @param chunks chunks written in the last run
   */
  public record RepoStatus(int files, int changed, int removed, int chunks) {}

  /**
   * The indexer's state, for {@code GET /api/code/status}.
   *
   * @param collection the Qdrant collection
   * @param running whether a run is in progress
   * @param lastStart when the last run started, or {@code null}
   * @param lastMillis how long the last finished run took
   * @param lastError the last run's error, or empty
   * @param repos per-repo results of the last finished run
   */
  public record Status(
      String collection,
      boolean running,
      @Nullable Instant lastStart,
      long lastMillis,
      String lastError,
      Map<String, RepoStatus> repos) {}

  private final CodeSearchProperties properties;
  private final CodeRepos repos;
  private final CodeIndexStore store;
  private final CodeEmbedder embedder;
  private final FileLister lister;
  private CodeKeywordIndex keywords;
  private final CodeChunker chunker = new CodeChunker();
  private final ScheduledExecutorService executor =
      Executors.newSingleThreadScheduledExecutor(
          r -> {
            final Thread thread = new Thread(r, "code-indexer");
            thread.setDaemon(true);
            return thread;
          });

  private volatile boolean collectionReady;
  private volatile boolean running;
  private volatile @Nullable Instant lastStart;
  private volatile long lastMillis;
  private volatile String lastError = "";
  private volatile Map<String, RepoStatus> lastRepos = Map.of();

  /**
   * Creates the indexer, listing files with git.
   *
   * @param properties the settings
   * @param repos finds the repos and their graphs
   * @param store the Qdrant collection
   * @param embedder the model chunks are embedded with
   */
  @Autowired
  public CodeIndexer(
      final CodeSearchProperties properties,
      final CodeRepos repos,
      final CodeIndexStore store,
      final CodeEmbedder embedder) {
    this(properties, repos, store, embedder, CodeIndexer::gitFiles);
  }

  /**
   * Creates the indexer with another file lister (tests).
   *
   * @param properties the settings
   * @param repos finds the repos and their graphs
   * @param store the Qdrant collection
   * @param embeddingModel the embedding model
   * @param lister lists a repo's files
   */
  CodeIndexer(
      final CodeSearchProperties properties,
      final CodeRepos repos,
      final CodeIndexStore store,
      final EmbeddingModel embeddingModel,
      final FileLister lister) {
    this(properties, repos, store, CodeEmbedder.of(embeddingModel), lister);
  }

  /**
   * Creates the indexer with a given embedder and file lister.
   *
   * @param properties the settings
   * @param repos finds the repos and their graphs
   * @param store the Qdrant collection
   * @param embedder the embedder
   * @param lister lists a repo's files
   */
  CodeIndexer(
      final CodeSearchProperties properties,
      final CodeRepos repos,
      final CodeIndexStore store,
      final CodeEmbedder embedder,
      final FileLister lister) {
    this.properties = properties;
    this.repos = repos;
    this.store = store;
    this.embedder = embedder;
    this.lister = lister;
  }

  /**
   * The keyword index to rebuild after a run that changed the collection (and after the first).
   *
   * @param keywords the keyword index
   */
  @Autowired(required = false)
  public void setKeywordIndex(final CodeKeywordIndex keywords) {
    this.keywords = keywords;
  }

  /** Schedules the periodic runs once the application is up. */
  @EventListener(ApplicationReadyEvent.class)
  public void start() {
    final long delay = properties.getInitialDelay().toMillis();
    final long interval = Math.max(60_000, properties.getSweepInterval().toMillis());
    // Fire-and-forget: runQuietly catches its own failures; runs until the executor stops.
    final ScheduledFuture<?> unused =
        executor.scheduleWithFixedDelay(this::runQuietly, delay, interval, TimeUnit.MILLISECONDS);
    log.info(
        "Code search: indexing {} into '{}' every {} min (first run in {} s)",
        properties.getRoots(),
        store.collection(),
        interval / 60_000,
        delay / 1000);
  }

  /** Stops the indexer thread. */
  @PreDestroy
  public void stop() {
    executor.shutdownNow();
  }

  /** Queues a run (after any run in progress); returns at once. */
  public void requestRun() {
    executor.execute(this::runQuietly);
  }

  /**
   * Returns the indexer's state.
   *
   * @return the status
   */
  public Status status() {
    return new Status(store.collection(), running, lastStart, lastMillis, lastError, lastRepos);
  }

  /** Runs once, logging instead of throwing (the scheduler stops a task that throws). */
  void runQuietly() {
    try {
      run();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } catch (Exception e) {
      lastError = java.util.Objects.toString(e.getMessage(), e.getClass().getSimpleName());
      log.warn("Code search: index run failed — {}", e.getMessage());
    }
  }

  /**
   * Brings the collection up to date with every repo. Called on the indexer's single thread, so
   * runs never overlap.
   *
   * @throws ExecutionException if Qdrant fails
   * @throws InterruptedException if interrupted
   */
  void run() throws ExecutionException, InterruptedException {
    running = true;
    lastStart = Instant.now();
    final long started = System.nanoTime();
    try {
      if (!collectionReady) {
        store.ensureCollection(embedder.dimension());
        collectionReady = true;
      }
      final Map<String, Map<String, String>> stored = store.fileHashes();
      final Map<String, Path> found = repos.repos();
      final Map<String, RepoStatus> results = new LinkedHashMap<>();
      for (final Map.Entry<String, Path> repo : found.entrySet()) {
        results.put(
            repo.getKey(),
            indexRepo(
                repo.getKey(), repo.getValue(), stored.getOrDefault(repo.getKey(), Map.of())));
      }
      for (final String gone : stored.keySet()) {
        if (!found.containsKey(gone)) {
          store.deleteRepo(gone);
          log.info("Code search: dropped repo '{}' (no longer under the roots)", gone);
        }
      }
      lastRepos = results;
      lastError = "";
      final int changed = results.values().stream().mapToInt(RepoStatus::changed).sum();
      final int removed = results.values().stream().mapToInt(RepoStatus::removed).sum();
      if (keywords != null && (changed + removed > 0 || !keywords.loaded())) keywords.rebuild();
      lastMillis = (System.nanoTime() - started) / 1_000_000;
      if (changed + removed > 0) {
        log.info(
            "Code search: {} repos, {} files re-embedded, {} removed in {} ms",
            results.size(),
            changed,
            removed,
            lastMillis);
      }
    } finally {
      running = false;
    }
  }

  // Ai-router#1: router.codesearch.reindex{repo, outcome} per repo indexed.
  private RepoStatus indexRepo(final String repo, final Path dir, final Map<String, String> stored)
      throws ExecutionException, InterruptedException {
    boolean ok = false;
    try {
      final RepoStatus status = indexFiles(repo, dir, stored);
      ok = status != null;
      return status == null ? new RepoStatus(stored.size(), 0, 0, 0) : status;
    } finally {
      RouterMeters.reindex(repo, ok);
    }
  }

  // The repo's files indexed; null when they can't be listed.
  private @Nullable RepoStatus indexFiles(
      final String repo, final Path dir, final Map<String, String> stored)
      throws ExecutionException, InterruptedException {
    List<String> files;
    try {
      files = lister.list(dir);
    } catch (IOException e) {
      log.warn("Code search: cannot list files of '{}' — {}", repo, e.getMessage());
      return null;
    }
    final Map<String, String> texts = new LinkedHashMap<>();
    for (final String path : files) {
      if (CodeChunker.language(path) == null || excluded(path)) continue;
      final String text = read(dir.resolve(path));
      if (text != null) texts.put(path, text);
    }
    final CodeGraph graph = repos.graph(dir, texts);
    final Set<String> seen = new HashSet<>();
    int changed = 0;
    int chunks = 0;
    for (final Map.Entry<String, String> file : texts.entrySet()) {
      final String path = file.getKey();
      final String text = file.getValue();
      seen.add(path);
      final String hash = sha256(CHUNKER_VERSION + "\0" + graph.embedKey(path) + "\0" + text);
      if (hash.equals(stored.get(path))) continue;
      final String language = CodeChunker.language(path);
      final List<PointStruct> points = points(repo, path, language, hash, graph, text);
      store.replaceFile(repo, path, points);
      changed++;
      chunks += points.size();
    }
    int removed = 0;
    for (final String path : stored.keySet()) {
      if (!seen.contains(path)) {
        store.replaceFile(repo, path, List.of());
        removed++;
      }
    }
    return new RepoStatus(seen.size(), changed, removed, chunks);
  }

  private boolean excluded(final String path) {
    for (final String segment : path.split("/")) {
      if (properties.getExcludeDirs().contains(segment)) return true;
    }
    return false;
  }

  /** The file's text, or {@code null} when it is missing, too big, binary or unreadable. */
  private @Nullable String read(final Path file) {
    try {
      if (!Files.isRegularFile(file) || Files.size(file) > properties.getMaxFileBytes()) {
        return null;
      }
      final byte[] bytes = Files.readAllBytes(file);
      for (final byte b : bytes) {
        if (b == 0) return null;
      }
      return new String(bytes, StandardCharsets.UTF_8);
    } catch (IOException e) {
      return null;
    }
  }

  private List<PointStruct> points(
      final String repo,
      final String path,
      final @Nullable String language,
      final String hash,
      final CodeGraph graph,
      final String text) {
    final List<CodeChunk> chunks = chunker.chunk(path, text);
    final boolean test = isTest(path);
    final List<String> summaries = new ArrayList<>(chunks.size());
    final List<String> texts = new ArrayList<>(chunks.size());
    for (final CodeChunk chunk : chunks) {
      final String summary = graph.summary(path, chunk.startLine(), chunk.endLine());
      summaries.add(summary);
      texts.add(embeddedText(repo, path, chunk, summary));
    }
    final List<float[]> embeddings = new ArrayList<>(texts.size());
    final int batch = Math.max(1, properties.getEmbedBatch());
    for (int from = 0; from < texts.size(); from += batch) {
      embeddings.addAll(
          embedder.embedAll(texts.subList(from, Math.min(texts.size(), from + batch))));
    }
    final String now = Instant.now().toString();
    final List<PointStruct> points = new ArrayList<>(chunks.size());
    for (int i = 0; i < chunks.size(); i++) {
      final CodeChunk chunk = chunks.get(i);
      final Map<String, Value> payload = new HashMap<>();
      payload.put(RagContract.TEXT_SEGMENT, value(chunk.code()));
      payload.put(CodeIndexStore.REPO, value(repo));
      payload.put(CodeIndexStore.PATH, value(path));
      payload.put(CodeIndexStore.LANGUAGE, value(language));
      payload.put(CodeIndexStore.KIND, value(chunk.kind()));
      payload.put(CodeIndexStore.SYMBOL, value(chunk.symbol()));
      payload.put(CodeIndexStore.START_LINE, value(chunk.startLine()));
      payload.put(CodeIndexStore.END_LINE, value(chunk.endLine()));
      payload.put(CodeIndexStore.TEST, value(test));
      payload.put(CodeIndexStore.SUMMARY, value(summaries.get(i)));
      payload.put(RagContract.DOC_HASH, value(hash));
      payload.put(RagContract.INGESTED_AT, value(now));
      final UUID id =
          UUID.nameUUIDFromBytes((repo + "/" + path + "#" + i).getBytes(StandardCharsets.UTF_8));
      points.add(
          PointStruct.newBuilder()
              .setId(PointIdFactory.id(id))
              .setVectors(VectorsFactory.vectors(embeddings.get(i)))
              .putAllPayload(payload)
              .build());
    }
    return points;
  }

  /**
   * The text a chunk is embedded as: where it is, what the knowledge graph says it does, then the
   * code.
   *
   * @param repo the repo name
   * @param path the file's path
   * @param chunk the chunk
   * @param summary the graph's summary, or empty
   * @return the text to embed
   */
  static String embeddedText(
      final String repo, final String path, final CodeChunk chunk, final String summary) {
    final StringBuilder text = new StringBuilder(repo).append('/').append(path);
    text.append(" — ").append(chunk.symbol()).append('\n');
    if (!summary.isEmpty()) text.append(summary).append('\n');
    return text.append(chunk.code()).toString();
  }

  /**
   * Whether a path is a test file.
   *
   * @param path a repo-relative path
   * @return {@code true} for test sources
   */
  static boolean isTest(final String path) {
    return TEST_FILE.matcher(path).find();
  }

  private static String sha256(final String text) {
    try {
      final MessageDigest digest = MessageDigest.getInstance("SHA-256");
      return HexFormat.of().formatHex(digest.digest(text.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  /**
   * Lists a repo's tracked files: not untracked ones, which may be scratch or secrets
   * (Ai-router#24). git's output goes to a file, so the timeout holds even when git hangs.
   *
   * @param repo the repo folder
   * @return repo-relative paths
   * @throws IOException if git cannot run or fails
   * @throws InterruptedException if interrupted
   */
  static List<String> gitFiles(final Path repo) throws IOException, InterruptedException {
    return listed(
        new ProcessBuilder("git", "-C", repo.toString(), "ls-files", "-z", "--cached"),
        TimeUnit.SECONDS.toMillis(GIT_TIMEOUT_SECONDS));
  }

  /**
   * Runs a command that lists files, NUL-separated, and reads what it wrote. Its own method so a
   * test can give it a command that hangs and a short wait (Ai-router#47).
   *
   * @param command the listing command; its output is sent to a file here
   * @param timeoutMillis how long it may run before it is killed
   * @return the paths it listed
   * @throws IOException if the command cannot run, fails or runs too long
   * @throws InterruptedException if interrupted
   */
  static List<String> listed(final ProcessBuilder command, final long timeoutMillis)
      throws IOException, InterruptedException {
    final Path listingFile = Files.createTempFile("code-index-ls-files", ".txt");
    final Process git =
        command.redirectErrorStream(true).redirectOutput(listingFile.toFile()).start();
    final String listing;
    try {
      if (!git.waitFor(timeoutMillis, TimeUnit.MILLISECONDS)) {
        git.destroyForcibly();
        throw new IOException("git ls-files timed out");
      }
      listing = Files.readString(listingFile, StandardCharsets.UTF_8);
    } finally {
      Files.deleteIfExists(listingFile);
    }
    if (git.exitValue() != 0) throw new IOException("git ls-files failed: " + listing.strip());
    final List<String> files = new ArrayList<>();
    for (final String path : listing.split("\0")) {
      if (!path.isEmpty()) files.add(path);
    }
    return files;
  }
}
