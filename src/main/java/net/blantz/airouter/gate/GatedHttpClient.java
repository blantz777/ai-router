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
package net.blantz.airouter.gate;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.http.client.HttpClient;
import dev.langchain4j.http.client.HttpClientBuilder;
import dev.langchain4j.http.client.HttpClientBuilderLoader;
import dev.langchain4j.http.client.HttpRequest;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import dev.langchain4j.http.client.sse.ServerSentEvent;
import dev.langchain4j.http.client.sse.ServerSentEventContext;
import dev.langchain4j.http.client.sse.ServerSentEventListener;
import dev.langchain4j.http.client.sse.ServerSentEventParser;
import java.io.IOException;
import java.time.Duration;
import org.jspecify.annotations.Nullable;

/**
 * A LangChain4j {@link HttpClient} that waits for a slot in the node's gate before each call, so
 * the agents' {@code OllamaChatModel}s go through the gates. The model comes from the request
 * body's {@code model}; a streamed call holds its slot until the stream closes or fails.
 */
public final class GatedHttpClient implements HttpClient {

  private static final ObjectMapper MAPPER = new ObjectMapper();

  private final HttpClient delegate;
  private final NodeGates gates;
  private final Priority priority;

  /**
   * Wraps a client.
   *
   * @param delegate the client that makes the calls
   * @param gates the gates
   * @param priority every call's priority
   */
  public GatedHttpClient(
      final HttpClient delegate, final NodeGates gates, final Priority priority) {
    this.delegate = delegate;
    this.gates = gates;
    this.priority = priority;
  }

  /**
   * A builder for {@code OllamaChatModel.builder().httpClientBuilder(...)}: LangChain4j's default
   * client, gated.
   *
   * @param gates the gates
   * @param priority every call's priority
   * @return the builder
   */
  public static HttpClientBuilder builder(final NodeGates gates, final Priority priority) {
    return new Builder(HttpClientBuilderLoader.loadHttpClientBuilder(), gates, priority);
  }

  @Override
  public SuccessfulHttpResponse execute(final HttpRequest request) {
    try (NodeGate.Permit ignored = acquire(request)) {
      return delegate.execute(request);
    }
  }

  @Override
  public void execute(
      final HttpRequest request,
      final ServerSentEventParser parser,
      final ServerSentEventListener listener) {
    final NodeGate.Permit permit = acquire(request);
    try {
      delegate.execute(request, parser, new Releasing(listener, permit));
    } catch (RuntimeException e) {
      permit.close();
      throw e;
    }
  }

  private NodeGate.Permit acquire(final HttpRequest request) {
    try {
      return gates.acquire(request.url(), model(request.body()), priority);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted while waiting for " + request.url(), e);
    }
  }

  /**
   * The {@code model} field of a JSON request body.
   *
   * @param body the body, or {@code null}
   * @return the model, or {@code null} when there is none
   */
  static @Nullable String model(final String body) {
    if (body == null || body.isBlank()) return null;
    try {
      final String model = MAPPER.readTree(body).path("model").asText("");
      return model.isEmpty() ? null : model;
    } catch (IOException e) {
      return null;
    }
  }

  /** Passes every event on and frees the slot when the stream closes or fails. */
  private static final class Releasing implements ServerSentEventListener {
    private final ServerSentEventListener listener;
    private final NodeGate.Permit permit;

    Releasing(final ServerSentEventListener listener, final NodeGate.Permit permit) {
      this.listener = listener;
      this.permit = permit;
    }

    @Override
    public void onOpen(final SuccessfulHttpResponse response) {
      listener.onOpen(response);
    }

    @Override
    public void onEvent(final ServerSentEvent event, final ServerSentEventContext context) {
      listener.onEvent(event, context);
    }

    @Override
    public void onEvent(final ServerSentEvent event) {
      listener.onEvent(event);
    }

    @Override
    public void onError(final Throwable error) {
      permit.close();
      listener.onError(error);
    }

    @Override
    public void onClose() {
      permit.close();
      listener.onClose();
    }
  }

  /** LangChain4j's default builder, with the client it builds gated. */
  private static final class Builder implements HttpClientBuilder {
    private final HttpClientBuilder delegate;
    private final NodeGates gates;
    private final Priority priority;

    Builder(final HttpClientBuilder delegate, final NodeGates gates, final Priority priority) {
      this.delegate = delegate;
      this.gates = gates;
      this.priority = priority;
    }

    @Override
    public Duration connectTimeout() {
      return delegate.connectTimeout();
    }

    @Override
    public HttpClientBuilder connectTimeout(final Duration timeout) {
      delegate.connectTimeout(timeout);
      return this;
    }

    @Override
    public Duration readTimeout() {
      return delegate.readTimeout();
    }

    @Override
    public HttpClientBuilder readTimeout(final Duration timeout) {
      delegate.readTimeout(timeout);
      return this;
    }

    @Override
    public HttpClient build() {
      return new GatedHttpClient(delegate.build(), gates, priority);
    }
  }
}
