package com.lantz.airouter.utils;

import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.service.TokenStream;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Collecting a streamed agent answer into a string ({@link #collectStream}).
 *
 * <p>This class once held a Coder+Critics review pipeline, file chunking and an analysis pipeline,
 * none of which had a caller left (review lives in {@code ReviewRouteHandler} and git-agent); they
 * went with {@code CoderReviewAgent} in Ai-router#25.
 */
public final class ToolUtils {

  private ToolUtils() {}

  /**
   * Collects a streaming {@link TokenStream} into a plain {@link String} by blocking the calling
   * thread until generation completes or fails.
   *
   * <p>Using a streaming model prevents HTTP read-timeout failures on slow nodes: tokens flow back
   * continuously, so the timeout clock never expires mid-generation. Ollama also detects a dropped
   * connection on the next token write and stops immediately, preventing duplicate inference runs
   * when the router retries.
   *
   * @param stream the token stream returned by a streaming {@code @AiService} method
   * @return the fully assembled response text
   * @throws RuntimeException if the stream errors or the waiting thread is interrupted
   */
  public static String collectStream(TokenStream stream) {
    StringBuilder sb = new StringBuilder();
    CountDownLatch latch = new CountDownLatch(1);
    AtomicReference<Throwable> err = new AtomicReference<>();
    stream
        .onPartialResponse(sb::append)
        .onCompleteResponse((ChatResponse r) -> latch.countDown())
        .onError(
            t -> {
              err.set(t);
              latch.countDown();
            })
        .start();
    try {
      latch.await();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new RuntimeException("Interrupted while collecting token stream", e);
    }
    if (err.get() != null) throw new RuntimeException(err.get());
    return sb.toString();
  }
}
