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
package net.blantz.airouter.effort;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.langchain4j.http.client.HttpClient;
import dev.langchain4j.http.client.HttpClientBuilder;
import dev.langchain4j.http.client.HttpRequest;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import dev.langchain4j.http.client.sse.ServerSentEventListener;
import dev.langchain4j.http.client.sse.ServerSentEventParser;
import java.io.IOException;
import java.time.Duration;
import org.jspecify.annotations.Nullable;

/**
 * A LangChain4j {@link HttpClient} that sets {@code think} to an effort level on gpt-oss chat
 * requests (Ai-router#5). LangChain4j's Ollama model takes {@code think} only as a Boolean, while
 * gpt-oss takes {@code "low"}, {@code "medium"} or {@code "high"}. The level is the request's own
 * ({@link ReasoningEffort#current()}), else the role's; requests to other models, and with neither,
 * pass unchanged.
 */
public final class ThinkEffortHttpClient implements HttpClient {

  private static final ObjectMapper MAPPER = new ObjectMapper();

  private final HttpClient delegate;
  private final @Nullable String roleEffort;

  /**
   * Wraps a client.
   *
   * @param delegate the client that makes the calls
   * @param roleEffort the role's level, or {@code null}/blank for none
   */
  public ThinkEffortHttpClient(final HttpClient delegate, final @Nullable String roleEffort) {
    this.delegate = delegate;
    this.roleEffort = ReasoningEffort.normalize(roleEffort);
  }

  /**
   * A builder whose clients set the effort; with no role effort, {@code builder} itself still sets
   * a request's own.
   *
   * @param builder the builder to wrap
   * @param roleEffort the role's level, or {@code null}/blank for none
   * @return the builder
   */
  public static HttpClientBuilder builder(
      final HttpClientBuilder builder, final @Nullable String roleEffort) {
    return new Builder(builder, roleEffort);
  }

  @Override
  public SuccessfulHttpResponse execute(final HttpRequest request) {
    return delegate.execute(withEffort(request));
  }

  @Override
  public void execute(
      final HttpRequest request,
      final ServerSentEventParser parser,
      final ServerSentEventListener listener) {
    delegate.execute(withEffort(request), parser, listener);
  }

  /**
   * The request with {@code think} set to the effort, when it is a gpt-oss call and there is one.
   *
   * @param request the request
   * @return it, or a copy with the new body
   */
  HttpRequest withEffort(final HttpRequest request) {
    final @Nullable String effort =
        ReasoningEffort.current() != null ? ReasoningEffort.current() : roleEffort;
    final String body = request.body();
    if (effort == null || body == null || body.isBlank()) {
      return request;
    }
    final JsonNode json;
    try {
      json = MAPPER.readTree(body);
    } catch (IOException e) {
      return request;
    }
    if (!(json instanceof ObjectNode object)
        || !ReasoningEffort.takesLevels(object.path("model").asText(null))) {
      return request;
    }
    object.put("think", effort);
    return HttpRequest.builder()
        .method(request.method())
        .url(request.url())
        .headers(request.headers())
        .body(object.toString())
        .build();
  }

  /** The wrapped builder, with the clients it builds setting the effort. */
  private static final class Builder implements HttpClientBuilder {
    private final HttpClientBuilder delegate;
    private final @Nullable String roleEffort;

    Builder(final HttpClientBuilder delegate, final @Nullable String roleEffort) {
      this.delegate = delegate;
      this.roleEffort = roleEffort;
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
      return new ThinkEffortHttpClient(delegate.build(), roleEffort);
    }
  }
}
