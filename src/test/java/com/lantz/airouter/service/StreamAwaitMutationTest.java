package com.lantz.airouter.service;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.langchain4j.model.chat.response.PartialResponse;
import dev.langchain4j.model.chat.response.PartialResponseContext;
import dev.langchain4j.model.chat.response.StreamingHandle;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("StreamAwait.Cancel")
class StreamAwaitMutationTest {

  @Test
  @DisplayName("a stream already cancelled is not cancelled again")
  void noSecondCancel() {
    final AtomicInteger cancels = new AtomicInteger();
    final StreamingHandle handle =
        new StreamingHandle() {
          @Override
          public void cancel() {
            cancels.incrementAndGet();
          }

          @Override
          public boolean isCancelled() {
            return cancels.get() > 0;
          }
        };
    final StreamAwait.Cancel cancel = new StreamAwait.Cancel();
    cancel
        .pieces(piece -> {}, new CompletableFuture<>())
        .accept(new PartialResponse("x"), new PartialResponseContext(handle));
    cancel.cancel();
    cancel.cancel();
    assertEquals(1, cancels.get());
  }
}
