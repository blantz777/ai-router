package com.lantz.airouter.config;

import java.util.function.Supplier;

/**
 * The tokens one request's model calls used, for the {@code usage} of a non-streamed answer
 * (Ai-router#21). {@link #count} runs a call and adds up what {@link TokenUsageMetrics} hears from
 * every agent model call made on that thread: Ollama's {@code prompt_eval_count} and {@code
 * eval_count}.
 *
 * <p>Calls run on other threads (the review route's second critic) are not counted. The prompt
 * count is what Ollama evaluated, so a follow-up whose conversation prefix Ollama had cached counts
 * less than the whole prompt.
 */
public final class RequestTokens {

  /**
   * A result and the tokens it took.
   *
   * @param value the call's result
   * @param inputTokens prompt tokens, or {@code null} when no call reported any
   * @param outputTokens tokens generated, or {@code null} when no call reported any
   * @param <T> the result type
   */
  public record Counted<T>(T value, Integer inputTokens, Integer outputTokens) {}

  private static final ThreadLocal<Integer[]> CURRENT = new ThreadLocal<>();

  private RequestTokens() {}

  /**
   * Runs a call, counting the tokens its model calls on this thread report. Nested counts add to
   * the outer one too.
   *
   * @param call the call
   * @param <T> its result type
   * @return its result and the tokens
   */
  public static <T> Counted<T> count(final Supplier<T> call) {
    final Integer[] outer = CURRENT.get();
    final Integer[] tally = {null, null};
    CURRENT.set(tally);
    final T value;
    try {
      value = call.get();
    } finally {
      if (outer == null) {
        CURRENT.remove();
      } else {
        CURRENT.set(outer);
        add(outer, tally[0], tally[1]);
      }
    }
    return new Counted<>(value, tally[0], tally[1]);
  }

  /** Adds one model call's counts to the request being counted on this thread, if any. */
  static void add(final Integer input, final Integer output) {
    final Integer[] tally = CURRENT.get();
    if (tally != null) add(tally, input, output);
  }

  private static void add(final Integer[] tally, final Integer input, final Integer output) {
    if (input != null) tally[0] = tally[0] == null ? input : tally[0] + input;
    if (output != null) tally[1] = tally[1] == null ? output : tally[1] + output;
  }
}
