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
package net.blantz.airouter.utils;

import static org.junit.jupiter.api.Assertions.*;

import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.rag.content.Content;
import dev.langchain4j.service.TokenStream;
import dev.langchain4j.service.tool.ToolExecution;
import java.util.List;
import java.util.function.Consumer;
import net.blantz.airouter.TestTokenStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

@DisplayName("ToolUtils")
class ToolUtilsTest {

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

    @Test
    @DisplayName("waits for a stream that completes later, on another thread")
    void waitsForAStreamThatCompletesLater() {
      assertEquals("late tokens", ToolUtils.collectStream(new LateStream("late ", "tokens")));
    }
  }

  @Nested
  @DisplayName("collectStream error handling")
  class CollectStreamErrors {

    @Test
    @DisplayName("rethrows as RuntimeException when the stream errors")
    void streamError() {
      TokenStream erroring = TestTokenStream.failing(new IllegalStateException("boom"));
      RuntimeException ex =
          assertThrows(RuntimeException.class, () -> ToolUtils.collectStream(erroring));
      assertTrue(ex.getCause() instanceof IllegalStateException);
    }

    @Test
    @DisplayName("an interrupted wait fails and leaves the thread interrupted for its caller")
    void anInterruptedWaitLeavesTheThreadInterrupted() {
      Thread.currentThread().interrupt();
      try {
        RuntimeException ex =
            assertThrows(
                RuntimeException.class, () -> ToolUtils.collectStream(TestTokenStream.pending()));
        assertTrue(ex.getMessage().contains("Interrupted"));
        assertTrue(Thread.currentThread().isInterrupted());
      } finally {
        Thread.interrupted();
      }
    }
  }

  /** Delivers its pieces from another thread a little after it is started, as a model does. */
  private static final class LateStream implements TokenStream {
    private final TokenStream delegate;

    LateStream(final String... pieces) {
      this.delegate = TestTokenStream.of(pieces);
    }

    @Override
    public TokenStream onPartialResponse(Consumer<String> handler) {
      delegate.onPartialResponse(handler);
      return this;
    }

    @Override
    public TokenStream onCompleteResponse(Consumer<ChatResponse> handler) {
      delegate.onCompleteResponse(handler);
      return this;
    }

    @Override
    public TokenStream onError(Consumer<Throwable> handler) {
      delegate.onError(handler);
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
      final Thread t =
          new Thread(
              () -> {
                try {
                  Thread.sleep(150);
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                }
                delegate.start();
              });
      t.setDaemon(true);
      t.start();
    }
  }
}
