package com.lantz.airouter.registry;

/**
 * Immutable runtime descriptor for one configured backend.
 *
 * <p>Produced by {@link com.lantz.airouter.config.BackendConfig.Entry#toEntry()} during Spring
 * context initialization. All fields are non-null after construction.
 *
 * @param id unique backend identifier used as the key in the health map
 * @param url base URL of the backend (e.g. {@code "http://host:11434"})
 * @param type protocol family; determines model discovery and request forwarding
 * @param role routing category for Ollama backends ({@code "brainiac"}, {@code "plan"}, {@code
 *     "code"}, {@code "review"}, {@code "rag"}, {@code "fast"}, {@code "vision"}); ignored for
 *     non-Ollama backends
 * @param apiKey auth token — blank for local Ollama, env-var value for cloud providers
 * @param label human-readable display name shown in {@code GET /v1/models}
 * @param defaultModel the model name this backend's LangChain4j agent is configured for; also the
 *     model warmed up at startup for Ollama backends
 * @param timeout request timeout string in {@code "Ns"} format (e.g. {@code "300s"})
 * @param numCtx Ollama {@code num_ctx} for this backend's model, or {@code 0} when unset
 */
public record BackendEntry(
    String id,
    String url,
    BackendType type,
    String role,
    String apiKey,
    String label,
    String defaultModel,
    String timeout,
    int numCtx) {

  /**
   * Creates an entry with no {@code num_ctx} set.
   *
   * @param id unique backend identifier
   * @param url base URL of the backend
   * @param type protocol family
   * @param role routing category
   * @param apiKey auth token
   * @param label display name
   * @param defaultModel configured model name
   * @param timeout request timeout string
   */
  public BackendEntry(
      String id,
      String url,
      BackendType type,
      String role,
      String apiKey,
      String label,
      String defaultModel,
      String timeout) {
    this(id, url, type, role, apiKey, label, defaultModel, timeout, 0);
  }
}
