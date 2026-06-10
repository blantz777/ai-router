package com.lantz.airouter;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.rag.content.Content;
import dev.langchain4j.service.TokenStream;
import dev.langchain4j.service.tool.ToolExecution;
import java.util.List;
import java.util.function.Consumer;

/**
 * Minimal {@link TokenStream} implementation for tests. Delivers the supplied text synchronously
 * when {@link #start()} is called — allowing {@code collectStream()} to unblock immediately.
 */
public class TestTokenStream implements TokenStream {

  private final String text;
  private Consumer<String> partialHandler;
  private Consumer<ChatResponse> completeHandler;
  private Consumer<Throwable> errorHandler;

  private TestTokenStream(String text) {
    this.text = text;
  }

  /** Factory method — returns a {@link TokenStream} that emits {@code text} then completes. */
  public static TokenStream of(String text) {
    return new TestTokenStream(text);
  }

  @Override
  public TokenStream onPartialResponse(Consumer<String> handler) {
    this.partialHandler = handler;
    return this;
  }

  @Override
  public TokenStream onCompleteResponse(Consumer<ChatResponse> handler) {
    this.completeHandler = handler;
    return this;
  }

  @Override
  public TokenStream onError(Consumer<Throwable> handler) {
    this.errorHandler = handler;
    return this;
  }

  @Override
  public TokenStream onNext(Consumer<String> handler) {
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

  @SuppressWarnings("deprecation")
  @Override
  public TokenStream onComplete(Consumer<Response<AiMessage>> handler) {
    return this;
  }

  @Override
  public TokenStream ignoreErrors() {
    return this;
  }

  @Override
  public void start() {
    if (partialHandler != null) partialHandler.accept(text);
    if (completeHandler != null) completeHandler.accept(null);
  }
}
