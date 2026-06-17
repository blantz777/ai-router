package com.lantz.airouter.utils;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.lantz.airouter.TestTokenStream;
import com.lantz.airouter.agents.CoderReviewAgent;
import com.lantz.airouter.agents.Critic1Agent;
import com.lantz.airouter.agents.Critic2Agent;
import com.lantz.airouter.agents.FastAgent;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.rag.content.Content;
import dev.langchain4j.service.TokenStream;
import dev.langchain4j.service.tool.ToolExecution;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
@DisplayName("ClusterTools")
class ToolUtilsTest {

  @Mock private CoderReviewAgent coderAgent;
  @Mock private Critic1Agent critic1Agent;
  @Mock private Critic2Agent critic2Agent;
  @Mock private FastAgent fastAgent;

  private ToolUtils toolUtils;

  @BeforeEach
  void setUp() {
    toolUtils = new ToolUtils(coderAgent, critic1Agent, critic2Agent, fastAgent);
  }

  // ── collectStream ─────────────────────────────────────────────────────────

  @Nested
  @DisplayName("collectStream")
  class CollectStream {

    @Test
    @DisplayName("assembles tokens into a single string")
    void assemblesTokens() {
      String result = ToolUtils.collectStream(TestTokenStream.of("hello world"));
      assertEquals("hello world", result);
    }

    @Test
    @DisplayName("returns empty string for empty stream")
    void emptyStream() {
      String result = ToolUtils.collectStream(TestTokenStream.of(""));
      assertEquals("", result);
    }
  }

  // ── runReviewPipeline ─────────────────────────────────────────────────────

  @Nested
  @DisplayName("runReviewPipeline")
  class RunReviewPipeline {

    @Test
    @DisplayName("combines coder and critic output into a report")
    void combinesOutput() {
      when(coderAgent.review(any(), any())).thenReturn(TestTokenStream.of("coder output"));
      when(critic1Agent.review(any(), any())).thenReturn(TestTokenStream.of("critic1 output"));
      when(critic2Agent.review(any(), any())).thenReturn(TestTokenStream.of("critic2 output"));

      String result = toolUtils.runReviewPipeline("int x = 1;", "key");

      assertAll(
          () -> assertTrue(result.contains("coder output")),
          () -> assertTrue(result.contains("critic1 output")),
          () -> assertTrue(result.contains("critic2 output")));
    }

    @Test
    @DisplayName("emits 'part N/T' progress when memory key carries a :chunk:N:T segment")
    void chunkProgressWithTotal() {
      when(coderAgent.review(any(), any())).thenReturn(TestTokenStream.of("coder"));
      when(critic1Agent.review(any(), any())).thenReturn(TestTokenStream.of("c1"));
      when(critic2Agent.review(any(), any())).thenReturn(TestTokenStream.of("c2"));
      List<String> progress = new ArrayList<>();
      toolUtils.runReviewPipeline("int x = 1;", "key:chunk:2:5", progress::add);
      assertTrue(progress.stream().anyMatch(m -> m.contains("part 2/5")));
    }

    @Test
    @DisplayName("emits legacy 'part N' progress when memory key has :chunk:N without total")
    void chunkProgressLegacy() {
      when(coderAgent.review(any(), any())).thenReturn(TestTokenStream.of("coder"));
      when(critic1Agent.review(any(), any())).thenReturn(TestTokenStream.of("c1"));
      when(critic2Agent.review(any(), any())).thenReturn(TestTokenStream.of("c2"));
      List<String> progress = new ArrayList<>();
      toolUtils.runReviewPipeline("int x = 1;", "key:chunk:3", progress::add);
      assertTrue(progress.stream().anyMatch(m -> m.contains("part 3")));
    }

    @Test
    @DisplayName("coder failure is reported inline without failing the pipeline")
    void coderFailureHandled() {
      when(coderAgent.review(any(), any())).thenThrow(new RuntimeException("coder down"));
      when(critic1Agent.review(any(), any())).thenReturn(TestTokenStream.of("c1"));
      when(critic2Agent.review(any(), any())).thenReturn(TestTokenStream.of("c2"));
      String result = toolUtils.runReviewPipeline("int x = 1;", "key", s -> {});
      assertAll(
          () -> assertTrue(result.contains("Coder unavailable")),
          () -> assertTrue(result.contains("c1")),
          () -> assertTrue(result.contains("c2")));
    }

    @Test
    @DisplayName("critic failures inside the pipeline are reported inline")
    void criticFailuresHandled() {
      when(coderAgent.review(any(), any())).thenReturn(TestTokenStream.of("coder"));
      when(critic1Agent.review(any(), any())).thenThrow(new RuntimeException("c1 down"));
      when(critic2Agent.review(any(), any())).thenThrow(new RuntimeException("c2 down"));
      String result = toolUtils.runReviewPipeline("int x = 1;", "key", s -> {});
      assertAll(
          () -> assertTrue(result.contains("Critic 1 unavailable")),
          () -> assertTrue(result.contains("Critic 2 unavailable")));
    }
  }

  // ── parallelCriticReview ──────────────────────────────────────────────────

  @Nested
  @DisplayName("parallelCriticReview")
  class ParallelCriticReview {

    @Test
    @DisplayName("merges both critic results")
    void mergesBothCritics() {
      when(critic1Agent.review(any(), any())).thenReturn(TestTokenStream.of("c1"));
      when(critic2Agent.review(any(), any())).thenReturn(TestTokenStream.of("c2"));

      String result = toolUtils.parallelCriticReview("key", "int x = 1;");

      assertAll(() -> assertTrue(result.contains("c1")), () -> assertTrue(result.contains("c2")));
    }

    @Test
    @DisplayName("gracefully handles critic 1 failure")
    void critic1Failure() {
      when(critic1Agent.review(any(), any())).thenThrow(new RuntimeException("timeout"));
      when(critic2Agent.review(any(), any())).thenReturn(TestTokenStream.of("c2"));

      String result = toolUtils.parallelCriticReview("key", "int x = 1;");

      assertAll(
          () -> assertTrue(result.contains("unavailable")),
          () -> assertTrue(result.contains("c2")));
    }

    @Test
    @DisplayName("gracefully handles critic 2 failure")
    void critic2Failure() {
      when(critic1Agent.review(any(), any())).thenReturn(TestTokenStream.of("c1"));
      when(critic2Agent.review(any(), any())).thenThrow(new RuntimeException("timeout"));

      String result = toolUtils.parallelCriticReview("key", "int x = 1;");

      assertAll(
          () -> assertTrue(result.contains("c1")),
          () -> assertTrue(result.contains("unavailable")));
    }
  }

  // ── escapeBraces ─────────────────────────────────────────────────────────

  @Nested
  @DisplayName("escapeBraces")
  class EscapeBraces {

    @Test
    @DisplayName("escapes double braces")
    void escapesBraces() {
      String result = ToolUtils.escapeBraces("{{hello}} {{world}}");
      assertEquals("{ {hello} } { {world} }", result);
    }

    @Test
    @DisplayName("leaves text without braces unchanged")
    void noChange() {
      String result = ToolUtils.escapeBraces("no braces here");
      assertEquals("no braces here", result);
    }
  }

  // ── collectStream error / interrupt branches ──────────────────────────────

  @Nested
  @DisplayName("collectStream error handling")
  class CollectStreamErrors {

    @Test
    @DisplayName("rethrows as RuntimeException when the stream errors")
    void streamError() {
      TokenStream erroring = new ErroringTokenStream(new IllegalStateException("boom"));
      RuntimeException ex =
          assertThrows(RuntimeException.class, () -> ToolUtils.collectStream(erroring));
      assertTrue(ex.getCause() instanceof IllegalStateException);
    }
  }

  /**
   * A {@link TokenStream} that fires only {@code onError} when started — exercises the err path.
   */
  private static final class ErroringTokenStream implements TokenStream {
    private final Throwable error;
    private Consumer<Throwable> errorHandler;

    ErroringTokenStream(Throwable error) {
      this.error = error;
    }

    @Override
    public TokenStream onPartialResponse(Consumer<String> handler) {
      return this;
    }

    @Override
    public TokenStream onCompleteResponse(Consumer<ChatResponse> handler) {
      return this;
    }

    @Override
    public TokenStream onError(Consumer<Throwable> handler) {
      this.errorHandler = handler;
      return this;
    }

    @Override
    public TokenStream onRetrieved(Consumer<List<Content>> handler) {
      return this;
    }

    @Override
    public TokenStream onToolExecuted(Consumer<ToolExecution> handler) {
      return this;
    }

    @Override
    public TokenStream ignoreErrors() {
      return this;
    }

    @Override
    public void start() {
      if (errorHandler != null) errorHandler.accept(error);
    }
  }

  // ── runAnalysisPipeline ───────────────────────────────────────────────────

  @Nested
  @DisplayName("runAnalysisPipeline")
  class RunAnalysisPipeline {

    @Test
    @DisplayName("with label emits labelled progress and prefixes analysis output")
    void withLabel() {
      when(fastAgent.chat(any(), any())).thenReturn("- bug A\n- issue B");
      List<String> progress = new ArrayList<>();
      String result =
          toolUtils.runAnalysisPipeline("int x = 1;", "memkey", "Foo.java", progress::add);
      assertAll(
          () -> assertTrue(result.startsWith("### Analysis")),
          () -> assertTrue(result.contains("- bug A")),
          () -> assertEquals(1, progress.size()),
          () -> assertTrue(progress.get(0).contains("Foo.java")));
    }

    @Test
    @DisplayName("3-arg overload uses the thread-local ProgressContext")
    void usesThreadLocalProgress() {
      when(fastAgent.chat(any(), any())).thenReturn("ctx analysis");
      // Exercises the runAnalysisPipeline(code, key, label) overload that resolves
      // ProgressContext.get() rather than taking an explicit progress consumer.
      String result = toolUtils.runAnalysisPipeline("int x = 1;", "memkey", "Bar.java");
      assertAll(
          () -> assertTrue(result.startsWith("### Analysis")),
          () -> assertTrue(result.contains("ctx analysis")));
    }

    @Test
    @DisplayName("with null label emits generic progress message")
    void nullLabel() {
      when(fastAgent.chat(any(), any())).thenReturn("analysis body");
      List<String> progress = new ArrayList<>();
      String result = toolUtils.runAnalysisPipeline("code", "memkey", null, progress::add);
      assertAll(
          () -> assertTrue(result.contains("analysis body")),
          () -> assertEquals(1, progress.size()),
          () -> assertTrue(progress.get(0).contains("Analyzing code")),
          () -> verify(fastAgent).chat(eq("memkey"), any()));
    }
  }

  // ── buildChunks ───────────────────────────────────────────────────────────

  @Nested
  @DisplayName("buildChunks")
  class BuildChunks {

    @Test
    @DisplayName("packs several small files into a single chunk")
    void smallFilesIntoOneChunk(@TempDir Path dir) throws IOException {
      Path a = Files.writeString(dir.resolve("A.java"), "class A {}");
      Path b = Files.writeString(dir.resolve("B.java"), "class B {}");
      List<String> chunks = toolUtils.buildChunks(List.of(a, b), dir);
      assertAll(
          () -> assertEquals(1, chunks.size()),
          () -> assertTrue(chunks.get(0).contains("A.java")),
          () -> assertTrue(chunks.get(0).contains("B.java")),
          () -> assertTrue(chunks.get(0).contains("class A {}")));
    }

    @Test
    @DisplayName("starts a new chunk when the running buffer would overflow MAX_CHUNK_CHARS")
    void overflowStartsNewChunk(@TempDir Path dir) throws IOException {
      String big = "x".repeat(ToolUtils.MAX_CHUNK_CHARS - 100);
      Path a = Files.writeString(dir.resolve("A.java"), big);
      Path b = Files.writeString(dir.resolve("B.java"), big);
      List<String> chunks = toolUtils.buildChunks(List.of(a, b), dir);
      // Each file (header + content + blank line) fits alone but together exceed the limit.
      assertAll(
          () -> assertEquals(2, chunks.size()),
          () -> assertTrue(chunks.get(0).contains("A.java")),
          () -> assertTrue(chunks.get(1).contains("B.java")));
    }

    @Test
    @DisplayName("splits a single oversized file across multiple chunks at line boundaries")
    void oversizedFileSplitAtLines(@TempDir Path dir) throws IOException {
      StringBuilder sb = new StringBuilder();
      for (int i = 0; i < 2000; i++) {
        sb.append("line number ").append(i).append('\n');
      }
      Path big = Files.writeString(dir.resolve("Big.java"), sb.toString());
      List<String> chunks = toolUtils.buildChunks(List.of(big), dir);
      assertAll(
          () -> assertTrue(chunks.size() > 1, "expected multiple chunks"),
          () -> chunks.forEach(c -> assertTrue(c.length() <= ToolUtils.MAX_CHUNK_CHARS)));
    }

    @Test
    @DisplayName("flushes the pending buffer before splitting an oversized file")
    void pendingBufferFlushedBeforeOversized(@TempDir Path dir) throws IOException {
      Path small = Files.writeString(dir.resolve("Small.java"), "class Small {}");
      StringBuilder sb = new StringBuilder();
      for (int i = 0; i < 2000; i++) {
        sb.append("content row ").append(i).append('\n');
      }
      Path big = Files.writeString(dir.resolve("Big.java"), sb.toString());
      List<String> chunks = toolUtils.buildChunks(List.of(small, big), dir);
      assertAll(
          () -> assertTrue(chunks.size() >= 2),
          () -> assertTrue(chunks.get(0).contains("Small.java")),
          () -> chunks.forEach(c -> assertTrue(c.length() <= ToolUtils.MAX_CHUNK_CHARS)));
    }

    @Test
    @DisplayName("skips unreadable files and continues")
    void skipsUnreadableFile(@TempDir Path dir) throws IOException {
      Path good = Files.writeString(dir.resolve("Good.java"), "class Good {}");
      Path missing = dir.resolve("DoesNotExist.java"); // never created → readString throws
      List<String> chunks = toolUtils.buildChunks(List.of(missing, good), dir);
      assertAll(
          () -> assertEquals(1, chunks.size()),
          () -> assertTrue(chunks.get(0).contains("Good.java")),
          () -> assertFalse(chunks.get(0).contains("DoesNotExist")));
    }

    @Test
    @DisplayName("empty file list yields no chunks")
    void emptyFileList(@TempDir Path dir) {
      assertTrue(toolUtils.buildChunks(List.of(), dir).isEmpty());
    }

    @Test
    @DisplayName("oversized file with one unsplittable run exceeding the limit still chunks")
    void oversizedSingleLine(@TempDir Path dir) throws IOException {
      // A single line longer than MAX_CHUNK_CHARS forces the lastIndexOf('\n') lookup to fail
      // (end <= start), exercising the hard-cut fallback inside splitAtLines.
      String oneHugeLine = "z".repeat(ToolUtils.MAX_CHUNK_CHARS * 2 + 500);
      Path big = Files.writeString(dir.resolve("Huge.java"), oneHugeLine);
      List<String> chunks = toolUtils.buildChunks(List.of(big), dir);
      // No newline to break on → splitAtLines hard-cuts at maxChars (+1 for the cut boundary).
      assertAll(
          () -> assertTrue(chunks.size() > 1),
          () -> chunks.forEach(c -> assertTrue(c.length() <= ToolUtils.MAX_CHUNK_CHARS + 1)));
    }
  }
}
