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

import com.fasterxml.jackson.databind.JsonNode;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.MultiGauge;
import io.micrometer.core.instrument.Tags;
import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import net.blantz.airouter.gate.NodeGate;
import net.blantz.airouter.gate.NodeGates;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * What each Ollama node has loaded, from the {@code /api/ps} answers the backend health monitor
 * reads every 30 s (group 3 of the observability plan; Ollama has no metrics endpoint):
 *
 * <ul>
 *   <li>{@code ollama.model.loaded{node, model, num_ctx}}: bytes in memory per loaded model;
 *   <li>{@code ollama.model.loads{node, model}}: a model appearing, or its context length changing
 *       (the reload two clients with different {@code num_ctx} cause), between two probes;
 *   <li>{@code ollama.up{node}}: 1 when the node answered the last probe.
 * </ul>
 *
 * A node is named by its gate ({@code cluster.ollama.<id>}), as in {@code router.chat.in.flight}.
 */
@Component
public class OllamaPsMetrics {

  private final NodeGates gates;
  private final MeterRegistry meters;
  private final MultiGauge loadedGauge;
  private final Map<String, Map<String, Loaded>> loaded = new LinkedHashMap<>();
  private final Map<String, AtomicInteger> up = new HashMap<>();
  private final Object lock = new Object();

  /** One loaded model: bytes in memory and context length. */
  private record Loaded(long bytes, long numCtx) {}

  /**
   * Creates the metrics on Micrometer's global registry.
   *
   * @param gates names nodes by URL
   */
  @Autowired
  public OllamaPsMetrics(final NodeGates gates) {
    this(gates, Metrics.globalRegistry);
  }

  OllamaPsMetrics(final NodeGates gates, final MeterRegistry meters) {
    this.gates = gates;
    this.meters = meters;
    this.loadedGauge =
        MultiGauge.builder("ollama.model.loaded")
            .description("Models an Ollama node has loaded (bytes in memory)")
            .baseUnit("bytes")
            .register(meters);
  }

  /**
   * A node answered {@code /api/ps}.
   *
   * @param url the node's base URL
   * @param ps the answer
   */
  public void seen(final String url, final JsonNode ps) {
    synchronized (lock) {
      seenLocked(url, ps);
    }
  }

  private void seenLocked(final String url, final JsonNode ps) {
    final String node = nodeOf(url);
    final Map<String, Loaded> now = new LinkedHashMap<>();
    ps.path("models")
        .forEach(
            m ->
                now.put(
                    m.path("name").asText(),
                    new Loaded(m.path("size").asLong(), m.path("context_length").asLong())));
    final Map<String, Loaded> before = loaded.put(node, now);
    if (before != null) {
      now.forEach(
          (model, l) -> {
            final Loaded was = before.get(model);
            if (was == null || was.numCtx() != l.numCtx()) {
              meters.counter("ollama.model.loads", "node", node, "model", model).increment();
            }
          });
    }
    upOf(node).set(1);
    publish();
  }

  /**
   * A node didn't answer {@code /api/ps}: down, and nothing known loaded.
   *
   * @param url the node's base URL
   */
  public void missed(final String url) {
    final String node = nodeOf(url);
    synchronized (lock) {
      upOf(node).set(0);
      if (loaded.remove(node) != null) publish();
    }
  }

  private AtomicInteger upOf(final String node) {
    return up.computeIfAbsent(
        node,
        n -> {
          final AtomicInteger v = new AtomicInteger();
          Gauge.builder("ollama.up", v, AtomicInteger::get)
              .description("1 when the Ollama node answered the last /api/ps probe")
              .tag("node", n)
              .register(meters);
          return v;
        });
  }

  private void publish() {
    final List<MultiGauge.Row<?>> rows = new ArrayList<>();
    loaded.forEach(
        (node, models) ->
            models.forEach(
                (model, l) ->
                    rows.add(
                        MultiGauge.Row.of(
                            Tags.of(
                                "node", node, "model", model, "num_ctx", Long.toString(l.numCtx())),
                            l.bytes()))));
    loadedGauge.register(rows, true);
  }

  /** The node a URL belongs to: its gate's id, else its host. */
  String nodeOf(final String url) {
    return gates
        .forUrl(url)
        .map(NodeGate::node)
        .orElseGet(
            () -> {
              try {
                final String host = URI.create(url).getHost();
                return host == null ? url : host;
              } catch (IllegalArgumentException e) {
                return url;
              }
            });
  }
}
