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
package net.blantz.airouter.gate;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import lombok.Data;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The gates' settings, from {@code cluster.properties}: the nodes ({@code
 * cluster.ollama.<id>.url}), their limits ({@code cluster.node.<id>.*}) and {@code cluster.gate.*}.
 */
@Data
@ConfigurationProperties("cluster")
public class GateProperties {

  /** {@code cluster.ollama.<id>}: one entry per Ollama node; a blank URL has no gate. */
  private Map<String, OllamaNode> ollama = new LinkedHashMap<>();

  /** {@code cluster.node.<id>}: each node's limits; a node without an entry gets the defaults. */
  private Map<String, Limits> node = new LinkedHashMap<>();

  /** {@code cluster.gate.*}: settings shared by every node. */
  private GateSettings gate = new GateSettings();

  /** One Ollama node. */
  @Data
  public static class OllamaNode {
    /** The node's Ollama URL, e.g. {@code http://10.0.1.247:11434}. */
    private @Nullable String url;

    /** The pass-through URL clients such as git-agent use; not read by the router. */
    private @Nullable String gatewayUrl;
  }

  /** A node's limits. */
  @Data
  public static class Limits {
    /**
     * Requests in flight per model: the node's {@code OLLAMA_NUM_PARALLEL} on a llama-server node,
     * 1 on an MLX node (its runner takes one request per model at a time).
     */
    private int slotsPerModel = 1;

    /** Requests in flight across the node's models; 0 or less means no cap. */
    private int maxInFlight;

    /** The longest a request waits in line before the caller gets "node busy". */
    private Duration maxWait = Duration.ofMinutes(10);
  }

  /** Settings shared by every node. */
  @Data
  public static class GateSettings {
    /** A request waiting this long counts as interactive, so background work isn't starved. */
    private Duration starvationAfter = Duration.ofMinutes(5);

    /**
     * A slot held this long is taken back (with a warning): a safety net for a caller that never
     * releases it. Longer than any real generation.
     */
    private Duration maxHold = Duration.ofHours(1);
  }
}
