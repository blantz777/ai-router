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
package net.blantz.airouter.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.PartialResponse;
import dev.langchain4j.model.chat.response.PartialResponseContext;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.ollama.OllamaStreamingChatModel;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * Ai-router#19, against a real Ollama: does cancelling LangChain4j's {@code StreamingHandle} stop
 * the stream (no more pieces, no completion)? Set {@code STREAM_CANCEL_URL} (an Ollama base URL)
 * and {@code STREAM_CANCEL_MODEL}; Ollama's server log then shows the request ending early.
 *
 * <pre>STREAM_CANCEL_URL=http://localhost:11434 STREAM_CANCEL_MODEL=qwen3.5:4b \
 *   ./gradlew :ai-router:test --rerun --tests '*StreamCancelLiveTest'</pre>
 */
@EnabledIfEnvironmentVariable(named = "STREAM_CANCEL_URL", matches = ".+")
class StreamCancelLiveTest {

  @Test
  void cancellingTheHandleStopsTheStream() throws Exception {
    final OllamaStreamingChatModel model =
        OllamaStreamingChatModel.builder()
            .baseUrl(System.getenv("STREAM_CANCEL_URL"))
            .modelName(System.getenv("STREAM_CANCEL_MODEL"))
            .numCtx(16384)
            .think(false)
            .timeout(Duration.ofMinutes(2))
            .build();
    final AtomicInteger pieces = new AtomicInteger();
    final AtomicBoolean completed = new AtomicBoolean();
    model.chat(
        ChatRequest.builder()
            .messages(UserMessage.from("Write a 2000-word essay about the history of bridges."))
            .build(),
        new StreamingChatResponseHandler() {
          @Override
          public void onPartialResponse(
              final PartialResponse partial, final PartialResponseContext context) {
            if (pieces.incrementAndGet() == 5) context.streamingHandle().cancel();
          }

          @Override
          public void onCompleteResponse(final ChatResponse response) {
            completed.set(true);
          }

          @Override
          public void onError(final Throwable error) {
            // a cancelled stream may report its closing here
          }
        });
    Thread.sleep(2_000);
    final int afterCancel = pieces.get();
    Thread.sleep(3_000);
    System.out.println("pieces at cancel+2s: " + afterCancel + ", at +5s: " + pieces.get());
    assertTrue(afterCancel >= 5);
    assertEquals(afterCancel, pieces.get(), "no pieces after the cancel settled");
    assertTrue(!completed.get(), "a cancelled stream doesn't complete");
  }
}
