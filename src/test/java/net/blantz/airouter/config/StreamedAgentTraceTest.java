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
package net.blantz.airouter.config;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.listener.ChatModelListener;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.output.TokenUsage;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.TokenStream;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import net.blantz.airouter.feedback.RequestTrace;
import net.blantz.airouter.registry.FailoverChatModel;
import net.blantz.airouter.registry.FailoverStreamingChatModel;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Ai-router#32: an agent's streamed answer finishes on the HTTP client's thread, not the request's,
 * yet the request still learns the model that answered.
 */
class StreamedAgentTraceTest {

  interface Agent {
    TokenStream answer(String question);
  }

  /** Answers on a thread of its own, like the HTTP client's, with the listeners it was given. */
  private static class OtherThreadModel implements StreamingChatModel {
    private final String model;

    OtherThreadModel(final String model) {
      this.model = model;
    }

    @Override
    public List<ChatModelListener> listeners() {
      return List.of(TokenUsageMetrics.INSTANCE);
    }

    @Override
    public void doChat(final ChatRequest request, final StreamingChatResponseHandler handler) {
      Thread.ofPlatform()
          .start(
              () -> {
                handler.onPartialResponse("ok");
                handler.onCompleteResponse(
                    ChatResponse.builder()
                        .aiMessage(AiMessage.from("ok"))
                        .modelName(model)
                        .tokenUsage(new TokenUsage(10, 1))
                        .build());
              });
    }
  }

  private static RequestTrace.Seen streamed(final StreamingChatModel model) {
    final Agent agent = AiServices.builder(Agent.class).streamingChatModel(model).build();
    final AtomicReference<RequestTrace.Seen> seen = new AtomicReference<>();
    RequestTrace.during(
        null,
        "s",
        "openai",
        "auto",
        () -> {
          final CompletableFuture<Void> done = new CompletableFuture<>();
          agent
              .answer("hi")
              .onPartialResponse(t -> {})
              .onCompleteResponse(r -> done.complete(null))
              .onError(done::completeExceptionally)
              .start();
          done.orTimeout(10, TimeUnit.SECONDS).join();
          seen.set(RequestTrace.seen());
        });
    return seen.get();
  }

  @Test
  @DisplayName("a streamed agent answer finished on another thread still names its model")
  void streamedAnswerNamesItsModel() {
    assertThat(streamed(new OtherThreadModel("qwen3.6:35b-mlx")).model())
        .isEqualTo("qwen3.6:35b-mlx");
  }

  @Test
  @DisplayName("a stream that fails over on the client's thread names the model that answered")
  void failoverOnAnotherThreadNamesItsModel() {
    final StreamingChatModel down =
        new OtherThreadModel("down") {
          @Override
          public void doChat(
              final ChatRequest request, final StreamingChatResponseHandler handler) {
            Thread.ofPlatform()
                .start(() -> handler.onError(new java.net.ConnectException("refused")));
          }
        };
    final var registry =
        org.mockito.Mockito.mock(net.blantz.airouter.registry.BackendRegistry.class);
    org.mockito.Mockito.when(registry.isHealthy(org.mockito.ArgumentMatchers.anyString()))
        .thenReturn(true);
    final FailoverStreamingChatModel failover =
        new FailoverStreamingChatModel(
            "plan",
            List.of(
                new FailoverChatModel.Member<>("a", down),
                new FailoverChatModel.Member<>("b", new OtherThreadModel("qwen3.8:27b-mlx"))),
            registry);
    assertThat(streamed(failover).model()).isEqualTo("qwen3.8:27b-mlx");
  }

  @Test
  @DisplayName("the caller's invocation id travels in the options of every failover attempt")
  void invocationTravelsInTheOptions() {
    final dev.langchain4j.model.chat.ChatRequestOptions none =
        dev.langchain4j.model.chat.ChatRequestOptions.builder().build();
    assertThat(FailoverStreamingChatModel.withInvocation(null)).isNull();
    assertThat(FailoverStreamingChatModel.withInvocation(none)).isSameAs(none);
    final java.util.UUID id = java.util.UUID.randomUUID();
    assertThat(
            dev.langchain4j.internal.CurrentInvocation.callWithId(
                    id, () -> FailoverStreamingChatModel.withInvocation(null))
                .invocationId())
        .isEqualTo(id);
    final var withAttribute =
        dev.langchain4j.model.chat.ChatRequestOptions.builder()
            .addListenerAttribute("k", "v")
            .invocationId(id)
            .build();
    final var carried = FailoverStreamingChatModel.withInvocation(withAttribute);
    assertThat(carried.invocationId()).isEqualTo(id);
    assertThat(carried.listenerAttributes()).containsEntry("k", "v");
  }

  @Test
  @DisplayName("a streamed answer's tool call, run on the model's thread, is traced in its request")
  void toolOnTheModelsThread() {
    final java.util.concurrent.atomic.AtomicInteger calls =
        new java.util.concurrent.atomic.AtomicInteger();
    final StreamingChatModel model =
        new OtherThreadModel("gpt-oss:120b") {
          @Override
          public void doChat(
              final ChatRequest request, final StreamingChatResponseHandler handler) {
            if (calls.incrementAndGet() > 1) {
              super.doChat(request, handler);
              return;
            }
            Thread.ofPlatform()
                .start(
                    () ->
                        handler.onCompleteResponse(
                            ChatResponse.builder()
                                .aiMessage(
                                    AiMessage.from(
                                        dev.langchain4j.agent.tool.ToolExecutionRequest.builder()
                                            .id("1")
                                            .name("web_search")
                                            .arguments("{}")
                                            .build()))
                                .build()));
          }
        };
    final dev.langchain4j.service.tool.ToolExecutor search =
        (call, memory) -> {
          RequestTrace.tool("web_search");
          RequestTrace.node("ultra128");
          return "results";
        };
    final Agent agent =
        AiServices.builder(Agent.class)
            .streamingChatModel(model)
            .tools(
                java.util.Map.of(
                    dev.langchain4j.agent.tool.ToolSpecification.builder()
                        .name("web_search")
                        .description("search")
                        .build(),
                    search))
            .build();
    final AtomicReference<RequestTrace.Seen> seen = new AtomicReference<>();
    RequestTrace.during(
        "streamed-tool",
        "s",
        "openai",
        "brainiac",
        () -> {
          final CompletableFuture<Void> done = new CompletableFuture<>();
          agent
              .answer("hi")
              .onPartialResponse(t -> {})
              .onCompleteResponse(r -> done.complete(null))
              .onError(done::completeExceptionally)
              .start();
          done.orTimeout(10, TimeUnit.SECONDS).join();
          seen.set(RequestTrace.seen());
        });
    assertThat(seen.get().node()).isEqualTo("ultra128");
    assertThat(seen.get().model()).isEqualTo("gpt-oss:120b");
    assertThat(RequestTrace.find("streamed-tool").orElseThrow().tool()).isEqualTo("web_search");
  }
}
