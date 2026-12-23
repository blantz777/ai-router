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

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import dev.langchain4j.http.client.HttpClient;
import dev.langchain4j.http.client.HttpClientBuilder;
import dev.langchain4j.http.client.HttpMethod;
import dev.langchain4j.http.client.HttpRequest;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import dev.langchain4j.http.client.sse.ServerSentEventListener;
import dev.langchain4j.http.client.sse.ServerSentEventParser;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ThinkEffortHttpClientTest {

  /** Records what it is asked to send. */
  private static final class Recording implements HttpClient {
    final List<HttpRequest> sent = new ArrayList<>();
    final SuccessfulHttpResponse response =
        SuccessfulHttpResponse.builder().statusCode(200).body("{}").build();

    @Override
    public SuccessfulHttpResponse execute(final HttpRequest request) {
      sent.add(request);
      return response;
    }

    @Override
    public void execute(
        final HttpRequest request,
        final ServerSentEventParser parser,
        final ServerSentEventListener listener) {
      sent.add(request);
    }
  }

  private static HttpRequest chat(final String body) {
    return HttpRequest.builder()
        .method(HttpMethod.POST)
        .url("http://ollama:11434/api/chat")
        .addHeader("Content-Type", "application/json")
        .body(body)
        .build();
  }

  @Test
  @DisplayName("a gpt-oss call gets the request's effort, else the role's")
  void setsThink() {
    final Recording recording = new Recording();
    final ThinkEffortHttpClient client = new ThinkEffortHttpClient(recording, "medium");

    final SuccessfulHttpResponse response =
        client.execute(chat("{\"model\":\"gpt-oss:120b\",\"think\":true}"));
    ReasoningEffort.during(
        "high", () -> client.execute(chat("{\"model\":\"gpt-oss:120b\"}"), null, null));

    assertAll(
        () -> assertSame(recording.response, response),
        () ->
            assertEquals(
                "{\"model\":\"gpt-oss:120b\",\"think\":\"medium\"}", recording.sent.get(0).body()),
        () ->
            assertEquals(
                "{\"model\":\"gpt-oss:120b\",\"think\":\"high\"}", recording.sent.get(1).body()),
        () -> assertEquals("http://ollama:11434/api/chat", recording.sent.get(1).url()),
        () ->
            assertEquals(
                List.of("application/json"), recording.sent.get(1).headers().get("Content-Type")));
  }

  @Test
  @DisplayName("other models, no effort, and bodies that aren't JSON objects pass unchanged")
  void leavesOthersAlone() {
    final ThinkEffortHttpClient none = new ThinkEffortHttpClient(new Recording(), "");
    final ThinkEffortHttpClient medium = new ThinkEffortHttpClient(new Recording(), "medium");
    final HttpRequest qwen = chat("{\"model\":\"qwen3.5:4b\",\"think\":false}");
    final HttpRequest gptOss = chat("{\"model\":\"gpt-oss:120b\"}");
    final HttpRequest notJson = chat("not json");
    final HttpRequest array = chat("[]");
    final HttpRequest get =
        HttpRequest.builder().method(HttpMethod.GET).url("http://ollama:11434/api/tags").build();
    assertAll(
        () -> assertSame(qwen, medium.withEffort(qwen)),
        () -> assertSame(gptOss, none.withEffort(gptOss)),
        () -> assertSame(notJson, medium.withEffort(notJson)),
        () -> assertSame(array, medium.withEffort(array)),
        () -> assertSame(get, medium.withEffort(get)));
  }

  @Test
  @DisplayName("the builder passes timeouts through and builds the wrapping client")
  void builder() {
    final Recording recording = new Recording();
    final Duration[] timeouts = new Duration[2];
    final HttpClientBuilder inner =
        new HttpClientBuilder() {
          @Override
          public Duration connectTimeout() {
            return timeouts[0];
          }

          @Override
          public HttpClientBuilder connectTimeout(final Duration timeout) {
            timeouts[0] = timeout;
            return this;
          }

          @Override
          public Duration readTimeout() {
            return timeouts[1];
          }

          @Override
          public HttpClientBuilder readTimeout(final Duration timeout) {
            timeouts[1] = timeout;
            return this;
          }

          @Override
          public HttpClient build() {
            return recording;
          }
        };
    final HttpClientBuilder builder = ThinkEffortHttpClient.builder(inner, "high");

    final HttpClientBuilder chained =
        builder.connectTimeout(Duration.ofSeconds(3)).readTimeout(Duration.ofSeconds(9));
    builder.build().execute(chat("{\"model\":\"gpt-oss:20b\"}"));

    assertAll(
        () -> assertSame(builder, chained),
        () -> assertSame(builder, builder.readTimeout(Duration.ofSeconds(9))),
        () -> assertEquals(Duration.ofSeconds(3), builder.connectTimeout()),
        () -> assertEquals(Duration.ofSeconds(9), builder.readTimeout()),
        () ->
            assertEquals(
                "{\"model\":\"gpt-oss:20b\",\"think\":\"high\"}", recording.sent.get(0).body()));
  }
}
