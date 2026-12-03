package com.lantz.airouter.utils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.lantz.airouter.TestTokenStream;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.rag.content.Content;
import dev.langchain4j.service.TokenStream;
import dev.langchain4j.service.tool.ToolExecution;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

class ToolUtilsMutationTest {

  /** Completes on another thread a little later, as a real model stream does. */
  private static final class LateStream implements TokenStream {
    private final TokenStream delegate = TestTokenStream.of("late ", "tokens");

    @Override
    public TokenStream onPartialResponse(final Consumer<String> handler) {
      delegate.onPartialResponse(handler);
      return this;
    }

    @Override
    public TokenStream onCompleteResponse(final Consumer<ChatResponse> handler) {
      delegate.onCompleteResponse(handler);
      return this;
    }

    @Override
    public TokenStream onError(final Consumer<Throwable> handler) {
      delegate.onError(handler);
      return this;
    }

    @Override
    public TokenStream onRetrieved(final Consumer<List<Content>> handler) {
      return this;
    }

    @Override
    public TokenStream onToolExecuted(final Consumer<ToolExecution> handler) {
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

  @Test
  void waitsForAStreamThatCompletesLater() {
    assertThat(ToolUtils.collectStream(new LateStream())).isEqualTo("late tokens");
  }

  @Test
  void interruptedWaitKeepsTheInterruptFlag() {
    Thread.currentThread().interrupt();
    try {
      assertThatThrownBy(() -> ToolUtils.collectStream(TestTokenStream.pending()))
          .hasMessageContaining("Interrupted");
      assertThat(Thread.currentThread().isInterrupted()).isTrue();
    } finally {
      Thread.interrupted();
    }
  }
}
