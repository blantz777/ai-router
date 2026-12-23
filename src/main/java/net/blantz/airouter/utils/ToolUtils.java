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
   * @param stream the token stream returned by a streaming AI service method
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
