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

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import lombok.Getter;
import lombok.Setter;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * Spring {@code @Configuration} and {@code @ConfigurationProperties} container for all {@code
 * backends[*].*} entries in {@code application.properties}.
 *
 * <p>Each list entry corresponds to one configured backend source (Ollama node, cloud API, etc.).
 * Declaration order is the failover-priority order used by {@link
 * net.blantz.airouter.registry.BackendRegistry#resolve}.
 *
 * <p>Example block in {@code backends.properties} (hosts and models come from {@code
 * cluster.properties}):
 *
 * <pre>
 * backends[0].id=ultra-strong
 * backends[0].url=${cluster.ollama.ultra128.url}
 * backends[0].type=ollama
 * backends[0].role=brainiac
 * backends[0].label=Strong - ${cluster.model.brainiac} - M1 Ultra 128
 * backends[0].default-model=${cluster.model.brainiac}
 * backends[0].timeout=300s
 * </pre>
 */
@Configuration
@ConfigurationProperties
public class BackendConfig {

  /** Creates the config container; Spring populates {@code backends} via property binding. */
  public BackendConfig() {}

  @Getter @Setter private List<Entry> backends = new ArrayList<>();

  // ── Convenience finders ───────────────────────────────────────────────────

  /**
   * Returns the first backend with the given {@code id}, if present.
   *
   * @param id backend identifier (e.g. {@code "ultra-strong"}, {@code "m4"})
   * @return the matching entry, or empty if none found
   */
  public Optional<Entry> findById(final String id) {
    return backends.stream().filter(b -> id.equals(b.getId())).findFirst();
  }

  /**
   * Returns the first backend with the given {@code role}, if present.
   *
   * @param role one of {@code "brainiac"}, {@code "plan"}, {@code "code"}, {@code "review"}, {@code
   *     "rag"}, {@code "fast"}, {@code "vision"}
   * @return the first entry with that role, or empty if none found
   */
  public Optional<Entry> findByRole(final String role) {
    return backends.stream().filter(b -> role.equals(b.getRole())).findFirst();
  }

  /**
   * Returns all backends whose {@code type} matches the given value, in declaration order.
   *
   * @param type backend type string (e.g. {@code "ollama"})
   * @return all matching entries, in declaration order
   */
  public List<Entry> findByType(final String type) {
    return backends.stream().filter(b -> type.equalsIgnoreCase(b.getType())).toList();
  }

  // ── Binding POJO ─────────────────────────────────────────────────────────

  /**
   * Mutable POJO that Spring's {@code @ConfigurationProperties} binds a single {@code
   * backends[N].*} block into. Call {@link #toEntry()} to obtain an immutable {@link BackendEntry}
   * for runtime use.
   */
  @Getter
  @Setter
  public static class Entry {

    /**
     * Creates the entry; Spring populates its fields via {@code backends[N].*} property binding.
     */
    public Entry() {}

    private String id = "";
    private String url = "";
    private String type = "ollama";
    private String role = "fast";
    private String apiKey = "";
    private @Nullable String label;
    private String defaultModel = "";
    private String timeout = "120s";

    /**
     * Ollama context window ({@code options.num_ctx}) for this backend's model, or {@code 0} to
     * leave it to Ollama. Every request to the model — the LangChain4j beans and the startup warmup
     * — sends this same value: Ollama reloads a model whenever {@code num_ctx} changes, so two
     * different values for one model cost a reload (~5 s for gpt-oss:120b) on every switch.
     */
    private int numCtx;

    /**
     * The model's context window in tokens, for routes that choose a backend by prompt size (the
     * {@code apple} route), or {@code 0} when unknown.
     */
    private int contextTokens;

    /**
     * Reasoning effort for a gpt-oss model ({@code low}, {@code medium}, {@code high};
     * Ai-router#5), sent as Ollama's {@code think} when the request doesn't name its own; blank for
     * none. Other models take {@code think} only as a Boolean and ignore it.
     */
    private String effort = "";

    /**
     * The discovered models this backend may serve; empty for all. An {@code fm serve} backend
     * lists {@code system} and {@code pcc} (Private Cloud Compute, off the device), so it allows
     * only {@code system}.
     */
    private List<String> models = new ArrayList<>();

    /**
     * Returns the display label; falls back to the {@code id} when not explicitly configured.
     *
     * @return the label, or the id when no label was set
     */
    public String getLabel() {
      return label != null ? label : id;
    }

    /**
     * Converts this mutable binding object to an immutable {@link BackendEntry} for runtime use.
     *
     * @return an immutable snapshot of this entry
     * @throws IllegalArgumentException if {@code type} does not match a {@link BackendType} name
     */
    public BackendEntry toEntry() {
      return new BackendEntry(
          id,
          url,
          BackendType.valueOf(type.toUpperCase(Locale.ROOT)),
          role != null ? role : "fast",
          apiKey != null ? apiKey : "",
          getLabel(),
          defaultModel != null ? defaultModel : "",
          timeout != null ? timeout : "120s",
          numCtx,
          contextTokens,
          models);
    }

    @Override
    public String toString() {
      return "BackendConfig.Entry{id='"
          + id
          + "', url='"
          + url
          + "', type='"
          + type
          + "', role='"
          + role
          + "'}";
    }
  }
}
