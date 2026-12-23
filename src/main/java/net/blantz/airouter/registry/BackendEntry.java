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

import java.util.List;

/**
 * Immutable runtime descriptor for one configured backend.
 *
 * <p>Produced by {@link net.blantz.airouter.registry.BackendConfig.Entry#toEntry()} during Spring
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
 * @param contextTokens the model's context window in tokens, for routes that pick a backend by
 *     prompt size ({@code apple}), or {@code 0} when unknown
 * @param models the discovered models this backend may serve, or empty for all of them (an {@code
 *     fm serve} backend lists {@code pcc}, Apple's off-device Private Cloud Compute, which must
 *     never be routed to)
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
    int numCtx,
    int contextTokens,
    List<String> models) {

  /** Copies {@code models} so the entry stays immutable. */
  public BackendEntry {
    models = models == null ? List.of() : List.copyOf(models);
  }

  /**
   * Creates an entry with no context size or model allowlist.
   *
   * @param id unique backend identifier
   * @param url base URL of the backend
   * @param type protocol family
   * @param role routing category
   * @param apiKey auth token
   * @param label display name
   * @param defaultModel configured model name
   * @param timeout request timeout string
   * @param numCtx Ollama {@code num_ctx}, or {@code 0}
   */
  public BackendEntry(
      String id,
      String url,
      BackendType type,
      String role,
      String apiKey,
      String label,
      String defaultModel,
      String timeout,
      int numCtx) {
    this(id, url, type, role, apiKey, label, defaultModel, timeout, numCtx, 0, List.of());
  }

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
