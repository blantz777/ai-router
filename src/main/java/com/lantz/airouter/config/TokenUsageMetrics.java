package com.lantz.airouter.config;

import dev.langchain4j.model.chat.listener.ChatModelListener;
import dev.langchain4j.model.chat.listener.ChatModelRequestContext;
import dev.langchain4j.model.chat.listener.ChatModelResponseContext;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.TokenUsage;
import io.micrometer.core.instrument.Metrics;

/**
 * Counts the tokens Ollama reports for every agent call (Ai-router#21), as {@code
 * airouter.tokens{model, kind=prompt|completion}} in {@code /actuator/prometheus}: Ollama's own
 * {@code prompt_eval_count} and {@code eval_count}, through LangChain4j's {@link TokenUsage}.
 *
 * <p>It also adds them to the request being counted on the calling thread ({@link RequestTokens}),
 * for a non-streamed answer's {@code usage}, and the model to the request's trace ({@code
 * RequestTrace}). A streamed answer ends on the HTTP client's thread, so the call's invocation id
 * is tied to the request when it starts, on the request's thread, and the model is recorded by that
 * id (Ai-router#32).
 *
 * <p>Not used to size the chat memory window: Ollama reuses the cached prefix of a conversation and
 * reports only the prompt tokens it had to evaluate, so a follow-up turn of thousands of tokens can
 * report a few dozen. The window keeps its 4-characters-a-token estimate.
 */
public final class TokenUsageMetrics implements ChatModelListener {

  /** The one listener every agent model shares. */
  public static final TokenUsageMetrics INSTANCE = new TokenUsageMetrics();

  private TokenUsageMetrics() {}

  @Override
  public void onRequest(final ChatModelRequestContext context) {
    com.lantz.airouter.feedback.RequestTrace.invocation(
        context.invocationId(), com.lantz.airouter.metrics.Spans.current());
  }

  @Override
  public void onResponse(final ChatModelResponseContext context) {
    // LangChain4j never passes a null response or request.
    final ChatResponse response = context.chatResponse();
    com.lantz.airouter.feedback.RequestTrace.model(
        context.invocationId(),
        response.modelName() != null ? response.modelName() : context.chatRequest().modelName());
    final TokenUsage usage = response.tokenUsage();
    if (usage == null) return;
    String model = response.modelName();
    if (model == null) model = context.chatRequest().modelName();
    final String tag = model == null ? "unknown" : model;
    count(tag, "prompt", usage.inputTokenCount());
    count(tag, "completion", usage.outputTokenCount());
    RequestTokens.add(usage.inputTokenCount(), usage.outputTokenCount());
  }

  private static void count(final String model, final String kind, final Integer tokens) {
    if (tokens != null && tokens > 0) {
      Metrics.counter("airouter.tokens", "model", model, "kind", kind).increment(tokens);
    }
  }
}
