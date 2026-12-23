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
package net.blantz.airouter.registry;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.internal.CurrentInvocation;
import dev.langchain4j.model.ModelProvider;
import dev.langchain4j.model.chat.Capability;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.ChatRequestOptions;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.CompleteToolCall;
import dev.langchain4j.model.chat.response.PartialResponse;
import dev.langchain4j.model.chat.response.PartialResponseContext;
import dev.langchain4j.model.chat.response.PartialThinking;
import dev.langchain4j.model.chat.response.PartialThinkingContext;
import dev.langchain4j.model.chat.response.PartialToolCall;
import dev.langchain4j.model.chat.response.PartialToolCallContext;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import java.net.ConnectException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import net.blantz.airouter.registry.FailoverChatModel.Member;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

@DisplayName("Failover models")
class FailoverChatModelTest {

  private final BackendRegistry registry = mock(BackendRegistry.class);
  private final ChatRequest request =
      ChatRequest.builder().messages(List.of(UserMessage.from("hi"))).build();

  /** A model that answers with its own default model name, as Ollama's would. */
  private static ChatModel answering(String name) {
    return new ChatModel() {
      @Override
      public ChatResponse doChat(ChatRequest r) {
        return ChatResponse.builder().aiMessage(AiMessage.from(r.parameters().modelName())).build();
      }

      @Override
      public ChatRequestParameters defaultRequestParameters() {
        return ChatRequestParameters.builder().modelName(name).build();
      }
    };
  }

  private static ChatModel failing(RuntimeException e) {
    ChatModel m = mock(ChatModel.class);
    when(m.chat(any(ChatRequest.class))).thenThrow(e);
    when(m.chat(any(ChatRequest.class), any(ChatRequestOptions.class))).thenThrow(e);
    return m;
  }

  @Nested
  @DisplayName("FailoverChatModel")
  class Blocking {

    @Test
    @DisplayName("an unreachable backend is marked and the next answers with its own model")
    void failsOver() {
      when(registry.isHealthy(any())).thenReturn(true);
      ChatModel model =
          new FailoverChatModel(
              "plan",
              List.of(
                  new Member<>("a", failing(new RuntimeException(new ConnectException("down")))),
                  new Member<>("b", answering("m2"))),
              registry);
      assertEquals("m2", model.chat(request).aiMessage().text());
      assertEquals("m2", model.doChat(request).aiMessage().text());
      assertEquals(
          "m2", model.chat(request, ChatRequestOptions.builder().build()).aiMessage().text());
      verify(registry, times(3)).markUnhealthy("a");
    }

    @Test
    @DisplayName("the caller's options reach the backend")
    void theCallersOptionsReachTheBackend() {
      when(registry.isHealthy(any())).thenReturn(true);
      ChatModel m = mock(ChatModel.class);
      ChatRequestOptions options = ChatRequestOptions.builder().build();
      ChatResponse withOptions =
          ChatResponse.builder().aiMessage(AiMessage.from("options")).build();
      when(m.chat(request, options)).thenReturn(withOptions);
      when(m.chat(request))
          .thenReturn(ChatResponse.builder().aiMessage(AiMessage.from("plain")).build());
      FailoverChatModel model =
          new FailoverChatModel("plan", List.of(new Member<>("a", m)), registry);
      assertSame(withOptions, model.chat(request, options));
    }

    @Test
    @DisplayName("an unhealthy backend is skipped; with none healthy every one is tried")
    void order() {
      when(registry.isHealthy("a")).thenReturn(false);
      when(registry.isHealthy("b")).thenReturn(true);
      ChatModel a = answering("m1");
      FailoverChatModel model =
          new FailoverChatModel(
              "plan", List.of(new Member<>("a", a), new Member<>("b", answering("m2"))), registry);
      assertEquals("m2", model.chat(request).aiMessage().text());
      when(registry.isHealthy("b")).thenReturn(false);
      assertEquals("m1", model.chat(request).aiMessage().text());
    }

    @Test
    @DisplayName("a failure of the request isn't retried; the last connectivity failure is thrown")
    void failures() {
      when(registry.isHealthy(any())).thenReturn(true);
      IllegalStateException bad = new IllegalStateException("prompt too long");
      FailoverChatModel model =
          new FailoverChatModel(
              "plan",
              List.of(new Member<>("a", failing(bad)), new Member<>("b", answering("m2"))),
              registry);
      assertSame(bad, assertThrows(IllegalStateException.class, () -> model.chat(request)));
      RuntimeException down = new RuntimeException(new ConnectException("down"));
      FailoverChatModel none =
          new FailoverChatModel("plan", List.of(new Member<>("a", failing(down))), registry);
      assertSame(down, assertThrows(RuntimeException.class, () -> none.chat(request)));
      assertThrows(
          IllegalArgumentException.class, () -> new FailoverChatModel("x", List.of(), registry));
    }

    @Test
    @DisplayName("parameters, provider and capabilities are the first backend's")
    void describesTheFirst() {
      ChatModel first = mock(ChatModel.class);
      when(first.provider()).thenReturn(ModelProvider.OLLAMA);
      when(first.supportedCapabilities())
          .thenReturn(Set.of(Capability.RESPONSE_FORMAT_JSON_SCHEMA));
      when(first.defaultRequestParameters())
          .thenReturn(ChatRequestParameters.builder().modelName("m1").build());
      FailoverChatModel model =
          new FailoverChatModel("plan", List.of(new Member<>("a", first)), registry);
      assertAll(
          () -> assertEquals(ModelProvider.OLLAMA, model.provider()),
          () ->
              assertEquals(
                  Set.of(Capability.RESPONSE_FORMAT_JSON_SCHEMA), model.supportedCapabilities()),
          () -> assertEquals("m1", model.defaultRequestParameters().modelName()));
    }
  }

  @Nested
  @DisplayName("FailoverStreamingChatModel")
  class Streaming {

    private final List<String> seen = new ArrayList<>();
    private final StreamingChatResponseHandler handler =
        new StreamingChatResponseHandler() {
          @Override
          public void onPartialResponse(String s) {
            seen.add(s);
          }

          @Override
          public void onPartialResponse(PartialResponse p, PartialResponseContext c) {
            seen.add("pr");
          }

          @Override
          public void onPartialThinking(PartialThinking t) {
            seen.add("think");
          }

          @Override
          public void onPartialThinking(PartialThinking t, PartialThinkingContext c) {
            seen.add("think2");
          }

          @Override
          public void onPartialToolCall(PartialToolCall t) {
            seen.add("ptc");
          }

          @Override
          public void onPartialToolCall(PartialToolCall t, PartialToolCallContext c) {
            seen.add("ptc2");
          }

          @Override
          public void onCompleteToolCall(CompleteToolCall t) {
            seen.add("ctc");
          }

          @Override
          public void onUnmappedRawEvent(Object e) {
            seen.add("raw");
          }

          @Override
          public void onCompleteResponse(ChatResponse r) {
            seen.add("done");
          }

          @Override
          public void onError(Throwable e) {
            seen.add("error:" + e.getMessage());
          }
        };

    /** A stream that fails with {@code error} after sending {@code before} pieces. */
    private StreamingChatModel stream(Throwable error, String... before) {
      return new StreamingChatModel() {
        @Override
        public void doChat(ChatRequest r, StreamingChatResponseHandler h) {
          for (String p : before) h.onPartialResponse(p);
          if (error != null) {
            h.onError(error);
          } else {
            h.onPartialResponse(null, null);
            h.onPartialThinking(null);
            h.onPartialThinking(null, null);
            h.onPartialToolCall(null);
            h.onPartialToolCall(null, null);
            h.onCompleteToolCall(null);
            h.onUnmappedRawEvent("x");
            // A real response: langchain4j-test's capture listener (on the test classpath)
            // rejects a null one, as a real model never sends it.
            h.onCompleteResponse(ChatResponse.builder().aiMessage(AiMessage.from("hi")).build());
          }
        }
      };
    }

    @Test
    @DisplayName("an unreachable backend before the first piece: the next one streams")
    void failsOverBeforeAnything() {
      when(registry.isHealthy(any())).thenReturn(true);
      StreamingChatModel model =
          new FailoverStreamingChatModel(
              "fast",
              List.of(
                  new Member<>("a", stream(new ConnectException("down"))),
                  new Member<>("b", stream(null, "hi"))),
              registry);
      model.chat(request, handler);
      assertEquals(
          List.of("hi", "pr", "think", "think2", "ptc", "ptc2", "ctc", "raw", "done"), seen);
      verify(registry).markUnhealthy("a");
    }

    @Test
    @DisplayName("after a piece, or for a request failure, the error reaches the caller")
    void errorsPassOn() {
      when(registry.isHealthy(any())).thenReturn(true);
      new FailoverStreamingChatModel(
              "fast",
              List.of(
                  new Member<>("a", stream(new ConnectException("cut"), "half")),
                  new Member<>("b", stream(null, "never"))),
              registry)
          .chat(request, ChatRequestOptions.builder().build(), handler);
      assertEquals(List.of("half", "error:cut"), seen);
      seen.clear();
      new FailoverStreamingChatModel(
              "fast",
              List.of(
                  new Member<>("a", stream(new IllegalStateException("bad"))),
                  new Member<>("b", stream(null, "never"))),
              registry)
          .doChat(request, handler);
      assertEquals(List.of("error:bad"), seen);
      verify(registry, never()).markUnhealthy(any());
    }

    @Test
    @DisplayName("a backend that throws instead of calling onError fails over too")
    void throwing() {
      when(registry.isHealthy(any())).thenReturn(true);
      StreamingChatModel thrower = mock(StreamingChatModel.class);
      doThrow(new RuntimeException(new ConnectException("refused")))
          .when(thrower)
          .chat(any(ChatRequest.class), any(StreamingChatResponseHandler.class));
      new FailoverStreamingChatModel(
              "fast",
              List.of(new Member<>("a", thrower), new Member<>("b", stream(null, "ok"))),
              registry)
          .chat(request, handler);
      assertEquals("ok", seen.get(0));
      StreamingChatModel only =
          new FailoverStreamingChatModel("fast", List.of(new Member<>("a", thrower)), registry);
      seen.clear();
      only.chat(request, handler);
      assertTrue(seen.get(0).startsWith("error:"));
      assertThrows(
          IllegalArgumentException.class,
          () -> new FailoverStreamingChatModel("x", List.of(), registry));
    }

    @Test
    @DisplayName("parameters, provider and capabilities are the first backend's")
    void describesTheFirst() {
      StreamingChatModel first = mock(StreamingChatModel.class);
      when(first.provider()).thenReturn(ModelProvider.OLLAMA);
      when(first.supportedCapabilities())
          .thenReturn(Set.of(Capability.RESPONSE_FORMAT_JSON_SCHEMA));
      when(first.defaultRequestParameters())
          .thenReturn(ChatRequestParameters.builder().modelName("m1").build());
      FailoverStreamingChatModel model =
          new FailoverStreamingChatModel("fast", List.of(new Member<>("a", first)), registry);
      assertAll(
          () -> assertEquals(ModelProvider.OLLAMA, model.provider()),
          () ->
              assertEquals(
                  Set.of(Capability.RESPONSE_FORMAT_JSON_SCHEMA), model.supportedCapabilities()),
          () -> assertEquals("m1", model.defaultRequestParameters().modelName()));
    }

    // A backend's listeners find the request by its invocation: the options handed on must name
    // it, whether the caller's options did or only the calling thread does.
    @Test
    @DisplayName("options naming an invocation are rebuilt, keeping it and their attributes")
    void optionsNamingAnInvocationAreRebuiltKeepingItAndTheirAttributes() {
      UUID id = UUID.randomUUID();
      ChatRequestOptions named =
          ChatRequestOptions.builder().addListenerAttribute("k", "v").invocationId(id).build();
      ChatRequestOptions carried = FailoverStreamingChatModel.withInvocation(named);
      assertNotSame(named, carried);
      assertEquals(id, carried.invocationId());
      assertEquals("v", carried.listenerAttributes().get("k"));
      UUID outer = UUID.randomUUID();
      assertEquals(
          id,
          CurrentInvocation.callWithId(
                  outer, () -> FailoverStreamingChatModel.withInvocation(named))
              .invocationId());
    }

    @Test
    @DisplayName("no options at all: the calling thread's invocation is carried, or none is")
    void noOptionsCarryTheThreadsInvocation() {
      assertNull(FailoverStreamingChatModel.withInvocation(null));
      UUID outer = UUID.randomUUID();
      ChatRequestOptions carried =
          CurrentInvocation.callWithId(
              outer, () -> FailoverStreamingChatModel.withInvocation(null));
      assertEquals(outer, carried.invocationId());
    }
  }
}
