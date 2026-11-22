package com.lantz.airouter.config;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.ModelProvider;
import dev.langchain4j.model.chat.listener.ChatModelResponseContext;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.TokenUsage;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.Map;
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

  private double tokens(final String model, final String kind) {
    final var c = registry.find("airouter.tokens").tag("model", model).tag("kind", kind).counter();
    return c == null ? 0 : c.count();
  }

  @Test
  void countsOllamasPromptAndCompletionTokensPerModel() {
    TokenUsageMetrics.INSTANCE.onResponse(context("qwen3.5:4b", null, new TokenUsage(181, 2)));
    TokenUsageMetrics.INSTANCE.onResponse(context(null, "gpt-oss:120b", new TokenUsage(40, 0)));
    TokenUsageMetrics.INSTANCE.onResponse(context(null, null, new TokenUsage(null, 5)));
    TokenUsageMetrics.INSTANCE.onResponse(context("x", null, null));

    assertThat(tokens("qwen3.5:4b", "prompt")).isEqualTo(181);
    assertThat(tokens("qwen3.5:4b", "completion")).isEqualTo(2);
    assertThat(tokens("gpt-oss:120b", "prompt")).isEqualTo(40);
    assertThat(tokens("gpt-oss:120b", "completion")).isZero();
    assertThat(tokens("unknown", "completion")).isEqualTo(5);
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
