package com.lantz.airouter;

import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.rag.content.Content;
import dev.langchain4j.service.TokenStream;
import dev.langchain4j.service.tool.ToolExecution;
import java.util.List;
import java.util.function.Consumer;

/**
 * Minimal {@link TokenStream} implementation for tests. Delivers the supplied pieces synchronously
 * when {@link #start()} is called — allowing {@code collectStream()} to unblock immediately — or
 * fails, or never finishes ({@link #failing}, {@link #pending}).
 */
public class TestTokenStream implements TokenStream {

  private final String[] pieces;
  private final Throwable failure;
  private final boolean finishes;
  private Consumer<String> partialHandler;
  private Consumer<ChatResponse> completeHandler;
  private Consumer<Throwable> errorHandler;

  private TestTokenStream(String[] pieces, Throwable failure, boolean finishes) {
    this.pieces = pieces;
    this.failure = failure;
    this.finishes = finishes;
  }

  /** Returns a {@link TokenStream} that emits each piece in order, then completes. */
  public static TokenStream of(String... pieces) {
    return new TestTokenStream(pieces, null, true);
  }

  /** Returns a {@link TokenStream} that reports {@code failure} to its error handler. */
  public static TokenStream failing(Throwable failure) {
    return new TestTokenStream(new String[0], failure, true);
  }

  /** Returns a {@link TokenStream} that starts but never completes or fails. */
  public static TokenStream pending() {
    return new TestTokenStream(new String[0], null, false);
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
    if (!finishes) return;
    if (failure != null) {
      if (errorHandler != null) errorHandler.accept(failure);
      return;
    }
    for (String piece : pieces) {
      if (partialHandler != null) partialHandler.accept(piece);
    }
    if (completeHandler != null) completeHandler.accept(null);
  }
}
