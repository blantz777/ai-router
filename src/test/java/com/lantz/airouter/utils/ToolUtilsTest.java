package com.lantz.airouter.utils;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.lantz.airouter.TestTokenStream;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.rag.content.Content;
import dev.langchain4j.service.TokenStream;
import dev.langchain4j.service.tool.ToolExecution;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

@DisplayName("ToolUtils")
class ToolUtilsTest {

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

  // ── parallelCriticReview ──────────────────────────────────────────────────

  // ── escapeBraces ─────────────────────────────────────────────────────────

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

  // ── buildChunks ───────────────────────────────────────────────────────────

}
