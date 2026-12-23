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
package net.blantz.airouter.wiring;

import dev.langchain4j.model.ollama.OllamaChatModel;
import dev.langchain4j.model.ollama.OllamaChatRequestParameters;
import dev.langchain4j.model.ollama.OllamaStreamingChatModel;
import java.time.Duration;
import net.blantz.airouter.config.TokenUsageMetrics;
import net.blantz.airouter.gate.GatedHttpClient;
import net.blantz.airouter.gate.NodeGates;
import net.blantz.airouter.gate.Priority;
import net.blantz.airouter.registry.BackendConfig;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Builds the agents' {@link OllamaChatModel} / {@link OllamaStreamingChatModel} beans from one
 * per-role definition, so a role's chat model and its streaming twin cannot drift apart.
 *
 * <p>The node coordinates (URL, model, timeout, {@code num_ctx}) come from the role's {@link
 * BackendConfig.Entry}; {@code num_ctx} is read only from {@link BackendConfig.Entry#getNumCtx()},
 * the same value the startup warmup sends, so the model loads once. Every call waits in its node's
 * gate ({@link NodeGates}) at {@link Priority#INTERACTIVE}. The generation options live in {@link
 * Role} in code rather than in properties: they are tuned to each agent's job and model, not
 * deployment knobs.
 */
public final class OllamaModelFactory {

  private static final Logger log = LoggerFactory.getLogger(OllamaModelFactory.class);

  /** Request timeout used when a backend's {@code timeout} is not of the form {@code "Ns"}. */
  static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(60);

  private OllamaModelFactory() {}

  /**
   * Generation options for one agent role. A {@code null} leaves Ollama's (or the model's) default.
   *
   * @param temperature sampling temperature
   * @param topP nucleus-sampling cutoff
   * @param numPredict maximum tokens to generate ({@code options.num_predict})
   * @param think whether the model may reason before answering ({@code false} disables thinking)
   * @param logRequests whether LangChain4j logs each request
   */
  public record ModelOptions(
      @Nullable Double temperature,
      @Nullable Double topP,
      @Nullable Integer numPredict,
      @Nullable Boolean think,
      boolean logRequests)
      implements java.io.Serializable {}

  /**
   * The per-role option table: one entry per agent role, shared by its chat and streaming beans.
   */
  public enum Role {
    /** PlannerAgent: a little creativity for plan structure. */
    PLANNER(new ModelOptions(0.3, 0.85, null, null, false)),

    /**
     * CoderAgent. numPredict=4096 fits a full class plus its tests (qwen3.8 hit the old 1536 cap
     * mid-test-class); thinking is off because qwen3.8 thinks by default and reasoning tokens would
     * count against numPredict and truncate the answer. Harmless on non-thinking models.
     */
    CODER(new ModelOptions(0.1, null, 4096, false, true)),

    /**
     * Critic1Agent and Critic2Agent. Thinking is off: with it on, qwen3.6 spent the whole
     * numPredict=2048 budget reasoning and every review came back empty ({@code
     * done_reason=length}).
     */
    CRITIC(new ModelOptions(0.1, null, 2048, false, true)),

    /** StrongAgent (brainiac): numPredict=4096 allows thorough multi-step analysis. */
    STRONG(new ModelOptions(0.3, 0.85, 4096, null, true)),

    /**
     * FastAgent and RagAgent: the latency-sensitive path, so thinking is off (qwen3.5 would
     * otherwise reason before answering).
     */
    FAST(new ModelOptions(0.5, null, 2048, false, true));

    private final ModelOptions options;

    Role(final ModelOptions options) {
      this.options = options;
    }

    /**
     * Returns this role's generation options.
     *
     * @return the options shared by the role's chat and streaming models
     */
    public ModelOptions options() {
      return options;
    }
  }

  /**
   * Builds the blocking chat model for a role.
   *
   * @param beanName the bean name, for the startup log line
   * @param backend the backend the role runs on
   * @param role the role whose options apply
   * @param gates the gates its calls wait in, or {@code null} for none
   * @return the configured chat model
   */
  public static OllamaChatModel chat(
      final String beanName,
      final BackendConfig.Entry backend,
      final Role role,
      final @Nullable NodeGates gates) {
    return chat(beanName, backend, role, gates, Priority.INTERACTIVE);
  }

  /**
   * Builds the blocking chat model for a role whose calls wait in the gate at a given priority
   * (scheduled jobs: {@link Priority#BACKGROUND}).
   *
   * @param beanName the bean name, for the startup log line
   * @param backend the backend the role runs on
   * @param role the role whose options apply
   * @param gates the gates its calls wait in, or {@code null} for none
   * @param priority every call's priority in the gate
   * @return the configured chat model
   */
  public static OllamaChatModel chat(
      final String beanName,
      final BackendConfig.Entry backend,
      final Role role,
      final @Nullable NodeGates gates,
      final Priority priority) {
    logBean(beanName, backend);
    return OllamaChatModel.builder()
        .baseUrl(backend.getUrl())
        .timeout(parseDuration(backend.getTimeout()))
        .httpClientBuilder(httpClientBuilder(gates, backend, priority))
        .logRequests(role.options().logRequests())
        .defaultRequestParameters(requestParameters(backend, role.options()))
        .listeners(java.util.List.of(TokenUsageMetrics.INSTANCE))
        .build();
  }

  /**
   * Builds the streaming twin of {@link #chat} for a role: the same backend and options.
   *
   * @param beanName the bean name, for the startup log line
   * @param backend the backend the role runs on
   * @param role the role whose options apply
   * @param gates the gates its calls wait in, or {@code null} for none
   * @return the configured streaming chat model
   */
  public static OllamaStreamingChatModel streaming(
      final String beanName,
      final BackendConfig.Entry backend,
      final Role role,
      final @Nullable NodeGates gates) {
    logBean(beanName, backend);
    return OllamaStreamingChatModel.builder()
        .baseUrl(backend.getUrl())
        .timeout(parseDuration(backend.getTimeout()))
        .httpClientBuilder(httpClientBuilder(gates, backend))
        .logRequests(role.options().logRequests())
        .defaultRequestParameters(requestParameters(backend, role.options()))
        .listeners(java.util.List.of(TokenUsageMetrics.INSTANCE))
        .build();
  }

  /**
   * The request parameters both twins share — the one place model, {@code num_ctx}, sampling,
   * thinking and {@code truncate(false)} are set. (LangChain4j's builders share a package-private
   * base type, so the parameters object is the common definition.)
   *
   * @param backend the backend the role runs on
   * @param options the role options
   * @return the default request parameters
   */
  static OllamaChatRequestParameters requestParameters(
      final BackendConfig.Entry backend, final ModelOptions options) {
    return OllamaChatRequestParameters.builder()
        .modelName(backend.getDefaultModel())
        .numCtx(numCtx(backend))
        .maxOutputTokens(options.numPredict())
        .think(options.think())
        .temperature(options.temperature())
        .topP(options.topP())
        .truncate(false)
        .build();
  }

  /**
   * LangChain4j's HTTP client, gated: each call waits for a slot on its node; a gpt-oss call gets
   * the request's reasoning effort, else the backend's ({@code backends[N].effort}, Ai-router#5).
   *
   * @param gates the gates, or {@code null} for none
   * @param backend the backend the role runs on
   * @return the builder the models use
   */
  static dev.langchain4j.http.client.HttpClientBuilder httpClientBuilder(
      final @Nullable NodeGates gates, final BackendConfig.Entry backend) {
    return httpClientBuilder(gates, backend, Priority.INTERACTIVE);
  }

  private static dev.langchain4j.http.client.HttpClientBuilder httpClientBuilder(
      final @Nullable NodeGates gates, final BackendConfig.Entry backend, final Priority priority) {
    return net.blantz.airouter.effort.ThinkEffortHttpClient.builder(
        GatedHttpClient.builder(gates == null ? NodeGates.ungated() : gates, priority),
        backend.getEffort());
  }

  private static void logBean(final String beanName, final BackendConfig.Entry backend) {
    log.info("ClusterConfig: {} → {} @ {}", beanName, backend.getDefaultModel(), backend.getUrl());
  }

  /**
   * Returns the backend's configured {@code num_ctx}, or {@code null} (Ollama's default) when none
   * is set. The warmup service sends the same value, so the model loads once with the context size
   * every request uses.
   *
   * @param backend the backend entry
   * @return its {@code num_ctx}, or {@code null} when unset
   */
  static @Nullable Integer numCtx(final BackendConfig.Entry backend) {
    return backend.getNumCtx() > 0 ? backend.getNumCtx() : null;
  }

  /**
   * Parses a duration string in the form {@code "Ns"} (e.g. {@code "60s"}) into a {@link Duration}.
   * Falls back to {@link #DEFAULT_TIMEOUT} on parse failure.
   *
   * @param value the configured timeout
   * @return the parsed duration, or the default
   */
  static Duration parseDuration(final String value) {
    Duration result = DEFAULT_TIMEOUT;
    if (value != null && value.endsWith("s")) {
      try {
        result = Duration.ofSeconds(Long.parseLong(value.substring(0, value.length() - 1)));
      } catch (NumberFormatException ignored) {
        // return default
      }
    }
    return result;
  }
}
