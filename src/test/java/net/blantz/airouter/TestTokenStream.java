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
package net.blantz.airouter;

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
  private java.util.function.BiConsumer<
          dev.langchain4j.model.chat.response.PartialResponse,
          dev.langchain4j.model.chat.response.PartialResponseContext>
      contextHandler;

  /** The stream's handle as its partial-response handler sees it; records a cancel. */
  public final Handle handle = new Handle();

  /** A {@link dev.langchain4j.model.chat.response.StreamingHandle} that remembers a cancel. */
  public static final class Handle implements dev.langchain4j.model.chat.response.StreamingHandle {
    private volatile boolean cancelled;

    @Override
    public void cancel() {
      cancelled = true;
    }

    @Override
    public boolean isCancelled() {
      return cancelled;
    }
  }

  private Consumer<ChatResponse> completeHandler;
  private Consumer<Throwable> errorHandler;
  private Consumer<List<Content>> retrievedHandler;
  private Consumer<ToolExecution> toolHandler;
  private List<Content> sources = List.of();
  private List<ToolExecution> tools = List.of();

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
  /** A stream that first reports these retrieved chunks and tool calls, then the pieces. */
  public static TokenStream grounded(
      List<Content> sources, List<ToolExecution> tools, String... pieces) {
    TestTokenStream stream = new TestTokenStream(pieces, null, true);
    stream.sources = sources;
    stream.tools = tools;
    return stream;
  }

  public static TokenStream pending() {
    return new TestTokenStream(new String[0], null, false);
  }

  @Override
  public TokenStream onPartialResponse(Consumer<String> handler) {
    this.partialHandler = handler;
    return this;
  }

  @Override
  public TokenStream onPartialResponseWithContext(
      java.util.function.BiConsumer<
              dev.langchain4j.model.chat.response.PartialResponse,
              dev.langchain4j.model.chat.response.PartialResponseContext>
          handler) {
    this.contextHandler = handler;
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
    this.retrievedHandler = handler;
    return this;
  }

  @Override
  public TokenStream onToolExecuted(Consumer<ToolExecution> handler) {
    this.toolHandler = handler;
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
    if (retrievedHandler != null && !sources.isEmpty()) retrievedHandler.accept(sources);
    if (toolHandler != null) tools.forEach(toolHandler);
    final var context = new dev.langchain4j.model.chat.response.PartialResponseContext(handle);
    for (String piece : pieces) {
      if (handle.isCancelled()) return; // like a cancelled stream: no more pieces, no completion
      if (partialHandler != null) partialHandler.accept(piece);
      if (contextHandler != null) {
        contextHandler.accept(
            new dev.langchain4j.model.chat.response.PartialResponse(piece), context);
      }
    }
    if (completeHandler != null) completeHandler.accept(null);
  }
}
