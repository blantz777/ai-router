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

import dev.langchain4j.internal.CurrentInvocation;
import dev.langchain4j.model.ModelProvider;
import dev.langchain4j.model.chat.Capability;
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
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.blantz.airouter.registry.FailoverChatModel.Member;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The streaming twin of {@link FailoverChatModel} (Ai-router#17): a stream that fails to reach its
 * backend before anything arrived is started again on the role's next healthy backend. Once a piece
 * has reached the caller, an error is passed on: the answer can't be restarted elsewhere.
 *
 * <p>The next attempt starts on the HTTP client's thread, where LangChain4j no longer knows which
 * AI-service invocation the call belongs to (it keeps that in a thread-local), so the invocation id
 * is read on the caller's thread and passed to every attempt in its options: the model listeners
 * then tie the answer to its request ({@code RequestTrace}, Ai-router#32).
 */
public final class FailoverStreamingChatModel implements StreamingChatModel {

  private static final Logger log = LoggerFactory.getLogger(FailoverStreamingChatModel.class);

  private final String role;
  private final List<Member<StreamingChatModel>> members;
  private final BackendRegistry registry;

  /**
   * Creates the model.
   *
   * @param role the role, for log lines
   * @param members the role's backends in failover order (at least one)
   * @param registry backend health
   */
  public FailoverStreamingChatModel(
      final String role,
      final List<Member<StreamingChatModel>> members,
      final BackendRegistry registry) {
    if (members.isEmpty()) throw new IllegalArgumentException("no backend for role " + role);
    this.role = role;
    this.members = List.copyOf(members);
    this.registry = registry;
  }

  @Override
  public void chat(final ChatRequest request, final StreamingChatResponseHandler handler) {
    chat(request, null, handler);
  }

  @Override
  public void chat(
      final ChatRequest request,
      final @Nullable ChatRequestOptions options,
      final StreamingChatResponseHandler handler) {
    start(FailoverChatModel.order(registry, members), 0, request, withInvocation(options), handler);
  }

  /**
   * The options with the caller's invocation id in them, so an attempt started on another thread
   * keeps it.
   *
   * @param options the caller's options, or {@code null}
   * @return options naming the invocation; {@code options} itself outside an invocation
   */
  public static @Nullable ChatRequestOptions withInvocation(
      final @Nullable ChatRequestOptions options) {
    final UUID id =
        CurrentInvocation.invocationId(options == null ? ChatRequestOptions.EMPTY : options);
    if (id == null) return options;
    final Map<Object, Object> attributes = options == null ? null : options.listenerAttributes();
    final ChatRequestOptions.Builder carried = ChatRequestOptions.builder().invocationId(id);
    if (attributes != null) carried.listenerAttributes(attributes);
    return carried.build();
  }

  @Override
  public void doChat(final ChatRequest request, final StreamingChatResponseHandler handler) {
    chat(request, null, handler);
  }

  private void start(
      final List<Member<StreamingChatModel>> order,
      final int index,
      final ChatRequest request,
      final @Nullable ChatRequestOptions options,
      final StreamingChatResponseHandler handler) {
    final Member<StreamingChatModel> m = order.get(index);
    final Attempt attempt =
        new Attempt(handler) {
          @Override
          public void onError(final Throwable error) {
            if (!started && index + 1 < order.size() && Connectivity.isFailure(error)) {
              registry.markUnhealthy(m.backendId());
              log.warn(
                  "Failover: role={} backend={} unreachable, streaming from the next — {}",
                  role,
                  m.backendId(),
                  error.getMessage());
              start(order, index + 1, request, options, handler);
            } else {
              handler.onError(error);
            }
          }
        };
    try {
      if (options == null) {
        m.model().chat(request, attempt);
      } else {
        m.model().chat(request, options, attempt);
      }
    } catch (RuntimeException e) {
      attempt.onError(e);
    }
  }

  /** Passes everything on to the caller and notes whether anything arrived. */
  private abstract static class Attempt implements StreamingChatResponseHandler {
    private final StreamingChatResponseHandler handler;
    volatile boolean started;

    Attempt(final StreamingChatResponseHandler handler) {
      this.handler = handler;
    }

    @Override
    public void onPartialResponse(final String partialResponse) {
      started = true;
      handler.onPartialResponse(partialResponse);
    }

    @Override
    public void onPartialResponse(
        final PartialResponse partialResponse, final PartialResponseContext context) {
      started = true;
      handler.onPartialResponse(partialResponse, context);
    }

    @Override
    public void onPartialThinking(final PartialThinking partialThinking) {
      started = true;
      handler.onPartialThinking(partialThinking);
    }

    @Override
    public void onPartialThinking(
        final PartialThinking partialThinking, final PartialThinkingContext context) {
      started = true;
      handler.onPartialThinking(partialThinking, context);
    }

    @Override
    public void onPartialToolCall(final PartialToolCall partialToolCall) {
      started = true;
      handler.onPartialToolCall(partialToolCall);
    }

    @Override
    public void onPartialToolCall(
        final PartialToolCall partialToolCall, final PartialToolCallContext context) {
      started = true;
      handler.onPartialToolCall(partialToolCall, context);
    }

    @Override
    public void onCompleteToolCall(final CompleteToolCall completeToolCall) {
      started = true;
      handler.onCompleteToolCall(completeToolCall);
    }

    @Override
    public void onUnmappedRawEvent(final Object event) {
      handler.onUnmappedRawEvent(event);
    }

    @Override
    public void onCompleteResponse(final ChatResponse completeResponse) {
      handler.onCompleteResponse(completeResponse);
    }
  }

  @Override
  public ChatRequestParameters defaultRequestParameters() {
    return members.get(0).model().defaultRequestParameters();
  }

  @Override
  public ModelProvider provider() {
    return members.get(0).model().provider();
  }

  @Override
  public Set<Capability> supportedCapabilities() {
    return members.get(0).model().supportedCapabilities();
  }
}
