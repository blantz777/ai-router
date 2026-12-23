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
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.ModelProvider;
import dev.langchain4j.model.chat.listener.ChatModelResponseContext;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.TokenUsage;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.Map;
import net.blantz.airouter.feedback.RequestTrace;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class TokenUsageMetricsTest {

  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

  @BeforeEach
  void add() {
    Metrics.addRegistry(registry);
  }

  @AfterEach
  void remove() {
    Metrics.removeRegistry(registry);
  }

  private static ChatModelResponseContext context(
      final String responseModel, final String requestModel, final TokenUsage usage) {
    final ChatResponse.Builder response = ChatResponse.builder().aiMessage(AiMessage.from("ok"));
    if (responseModel != null) response.modelName(responseModel);
    if (usage != null) response.tokenUsage(usage);
    final ChatRequest.Builder request = ChatRequest.builder().messages(UserMessage.from("hi"));
    if (requestModel != null) request.modelName(requestModel);
    return new ChatModelResponseContext(
        response.build(), request.build(), ModelProvider.OLLAMA, Map.of());
  }

  private Counter counter(final String model, final String kind) {
    return registry.find("airouter.tokens").tag("model", model).tag("kind", kind).counter();
  }

  private double tokens(final String model, final String kind) {
    final Counter c = counter(model, kind);
    return c == null ? 0 : c.count();
  }

  @Test
  void countsOllamasPromptAndCompletionTokensPerModel() {
    TokenUsageMetrics.INSTANCE.onResponse(context("qwen3.5:4b", null, new TokenUsage(181, 2)));
    TokenUsageMetrics.INSTANCE.onResponse(context(null, "gpt-oss:120b", new TokenUsage(40, 0)));
    TokenUsageMetrics.INSTANCE.onResponse(context(null, null, new TokenUsage(null, 5)));
    TokenUsageMetrics.INSTANCE.onResponse(context("x", null, null));
    TokenUsageMetrics.INSTANCE.onResponse(context(null, "zero-model", new TokenUsage(0, 3)));

    assertThat(tokens("qwen3.5:4b", "prompt")).isEqualTo(181);
    assertThat(tokens("qwen3.5:4b", "completion")).isEqualTo(2);
    assertThat(tokens("gpt-oss:120b", "prompt")).isEqualTo(40);
    assertThat(tokens("gpt-oss:120b", "completion")).isZero();
    // Zero tokens make no counter at all, rather than one that reads 0. (A model no other test
    // names: the global registry hands a newly added one every counter made before it.)
    assertThat(counter("zero-model", "prompt")).isNull();
    assertThat(tokens("zero-model", "completion")).isEqualTo(3.0);
    assertThat(tokens("unknown", "completion")).isEqualTo(5);
  }

  @Test
  void theRequestsModelIsTracedWhenTheResponseNamesNone() {
    RequestTrace.during(
        "tokens-model",
        "s",
        "OPENAI",
        "auto",
        () -> TokenUsageMetrics.INSTANCE.onResponse(context(null, "gpt-oss:120b", null)));

    assertThat(RequestTrace.find("tokens-model").orElseThrow().models())
        .containsExactly("gpt-oss:120b");
  }

  @Test
  @org.junit.jupiter.api.DisplayName("adds each call to the request being counted on its thread")
  void countsTheRequest() {
    final RequestTokens.Counted<String> counted =
        RequestTokens.count(
            () -> {
              TokenUsageMetrics.INSTANCE.onResponse(context("m", null, new TokenUsage(30, 4)));
              return "a";
            });
    org.junit.jupiter.api.Assertions.assertEquals(30, counted.inputTokens());
    org.junit.jupiter.api.Assertions.assertEquals(4, counted.outputTokens());
  }
}
