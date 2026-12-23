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

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import net.blantz.airouter.feedback.RequestTrace;
import net.blantz.airouter.metrics.Spans;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * The router's gates: one {@link NodeGate} per Ollama node ({@code cluster.ollama.<id>.url}), found
 * by node id (the pass-through) or by a call's URL (the router's own calls). A URL that is no
 * node's (a cloud backend, Apple's {@code fm serve}) has no gate.
 *
 * <p>Metrics (Prometheus names in brackets): {@code router.gate.active{node,model}}
 * [router_gate_active], {@code router.gate.waiting{node,model,priority}} [router_gate_waiting],
 * {@code router.gate.oldest.wait{node,model}} [router_gate_oldest_wait_seconds], {@code
 * router.gate.wait{node,model,priority,outcome}} [router_gate_wait_seconds_*] and {@code
 * router.chat.in.flight{node}} [router_chat_in_flight].
 */
@Component
@EnableConfigurationProperties(GateProperties.class)
public class NodeGates {

  private static final Logger log = LoggerFactory.getLogger(NodeGates.class);

  private static final String NODE = "node";
  private static final String MODEL = "model";

  private final Map<String, NodeGate> byId = new LinkedHashMap<>();
  private final Map<String, NodeGate> byAddress = new LinkedHashMap<>();
  private final @Nullable MeterRegistry meters;
  private final Set<String> metered = ConcurrentHashMap.newKeySet();

  /** Models metered per node at most: the names come from clients (Ai-router#22). */
  static final int MAX_METERED_MODELS = 32;

  /**
   * Creates the gates from {@code cluster.ollama.*}, {@code cluster.node.*} and {@code
   * cluster.gate.*}.
   *
   * @param properties the settings
   * @param meters where the metrics go
   */
  @Autowired
  public NodeGates(final GateProperties properties, final @Nullable MeterRegistry meters) {
    this(properties, meters, System::nanoTime);
  }

  NodeGates(
      final GateProperties properties,
      final @Nullable MeterRegistry meters,
      final LongSupplier clock) {
    this.meters = meters;
    properties
        .getOllama()
        .forEach(
            (id, node) -> {
              final String address = address(node.getUrl());
              if (address == null) return;
              final GateProperties.Limits limits =
                  properties.getNode().getOrDefault(id, new GateProperties.Limits());
              final NodeGate gate =
                  new NodeGate(
                      id,
                      new NodeGate.Settings(
                          limits.getSlotsPerModel(),
                          limits.getMaxInFlight(),
                          limits.getMaxWait(),
                          properties.getGate().getStarvationAfter(),
                          properties.getGate().getMaxHold()),
                      clock,
                      (model, priority, nanos, outcome) ->
                          recordWait(id, model, priority, nanos, outcome));
              byId.put(id, gate);
              byAddress.putIfAbsent(address, gate);
              if (meters != null) {
                Gauge.builder("router.chat.in.flight", gate, NodeGate::inFlight)
                    .description("Requests in flight on an Ollama node, through its gate")
                    .tag(NODE, id)
                    .register(meters);
              }
              log.info(
                  "NodeGate {} ({}): {} slot(s) per model, node cap {}, max wait {}",
                  id,
                  address,
                  gate.settings().slotsPerModel(),
                  gate.settings().maxInFlight() > 0 ? gate.settings().maxInFlight() : "none",
                  gate.settings().maxWait());
            });
  }

  /**
   * Gates with no nodes: every call passes. For tests and callers built without Spring.
   *
   * @return gates that gate nothing
   */
  public static NodeGates ungated() {
    return new NodeGates(new GateProperties(), null);
  }

  /**
   * The gate for a node id.
   *
   * @param node the node id
   * @return its gate, or empty for an unknown id
   */
  public Optional<NodeGate> gate(final String node) {
    return Optional.ofNullable(byId.get(node));
  }

  /**
   * The gate a call to {@code url} goes through, matched by host and port.
   *
   * @param url a URL on some node (any path)
   * @return the node's gate, or empty when the URL is no node's
   */
  public Optional<NodeGate> forUrl(final String url) {
    final String address = address(url);
    return address == null ? Optional.empty() : Optional.ofNullable(byAddress.get(address));
  }

  /**
   * Waits for a slot on the node {@code url} belongs to; passes at once when it is no node's.
   *
   * @param url the URL the call goes to
   * @param model the model the call is for
   * @param priority the call's priority
   * @return the held slot (close it when the call and its stream are done)
   * @throws NodeBusyException when no slot came free in time
   * @throws InterruptedException when the waiting thread is interrupted
   */
  public NodeGate.Permit acquire(
      final String url, final @Nullable String model, final Priority priority)
      throws InterruptedException {
    final Optional<NodeGate> gate = forUrl(url);
    if (gate.isEmpty()) return NodeGate.NONE;
    return acquire(gate.get(), model, priority);
  }

  /**
   * Waits for a slot on a node by id.
   *
   * @param gate the node's gate
   * @param model the model the call is for
   * @param priority the call's priority
   * @return the held slot
   * @throws NodeBusyException when no slot came free in time
   * @throws InterruptedException when the waiting thread is interrupted
   */
  public NodeGate.Permit acquire(
      final NodeGate gate, final @Nullable String model, final Priority priority)
      throws InterruptedException {
    meter(gate, model);
    // The chat metrics' node tag (router.chat.*): the request this thread answers ran here.
    RequestTrace.node(gate.node());
    // Ai-router#1 phase G: the wait for a slot, then the call that holds it, as two spans.
    final NodeGate.Permit held;
    try (Spans.OpenSpan wait =
        Spans.open("gate.wait", NODE, gate.node(), MODEL, model, "priority", priority.tag())) {
      try {
        held = gate.acquire(model, priority);
      } catch (InterruptedException | RuntimeException e) {
        wait.error(e);
        throw e;
      }
    }
    final Spans.OpenSpan call = Spans.start("model.call", NODE, gate.node(), MODEL, model);
    return () -> {
      try (call) {
        held.close();
      }
    };
  }

  /**
   * Takes a model out of use on the node {@code url} belongs to ({@link NodeGate#reserve}); does
   * nothing when the URL is no node's.
   *
   * @param url the node's URL
   * @param model the model
   * @param priority where in the line the reservation waits
   * @return the reservation (close it to put the model back in use)
   * @throws NodeBusyException when the model's requests weren't done in time
   * @throws InterruptedException when the waiting thread is interrupted
   */
  public NodeGate.Permit reserve(final String url, final String model, final Priority priority)
      throws InterruptedException {
    final Optional<NodeGate> gate = forUrl(url);
    return gate.isEmpty() ? NodeGate.NONE : gate.get().reserve(model, priority);
  }

  /**
   * Requests waiting for a model on the node {@code url} belongs to.
   *
   * @param url the node's URL
   * @param model the model
   * @return the count; 0 when the URL is no node's
   */
  public int queued(final String url, final String model) {
    return forUrl(url).map(g -> g.queued(model)).orElse(0);
  }

  /**
   * Every node's state, in configuration order.
   *
   * @return one snapshot per node
   */
  public List<NodeGate.Snapshot> snapshot() {
    final List<NodeGate.Snapshot> out = new ArrayList<>();
    byId.values().forEach(g -> out.add(g.snapshot()));
    return out;
  }

  // Registers a (node, model)'s gauges the first time the model is seen there.
  private void meter(final NodeGate gate, final @Nullable String model) {
    final String key = NodeGate.modelKey(model);
    final String prefix = gate.node() + '\u0000';
    if (meters == null || metered.contains(prefix + key)) return;
    if (metered.stream().filter(m -> m.startsWith(prefix)).count() >= MAX_METERED_MODELS) {
      return; // past the cap: still gated, just not metered
    }
    if (!metered.add(prefix + key)) return;
    Gauge.builder("router.gate.active", gate, g -> g.active(key))
        .description("Requests in flight for a model on a node")
        .tags(NODE, gate.node(), MODEL, key)
        .register(meters);
    Gauge.builder("router.gate.oldest.wait", gate, g -> g.oldestWaitSeconds(key))
        .description("How long the longest-waiting request for a model has waited")
        .baseUnit("seconds")
        .tags(NODE, gate.node(), MODEL, key)
        .register(meters);
    for (final Priority p : Priority.values()) {
      Gauge.builder("router.gate.waiting", gate, g -> g.waiting(key, p))
          .description("Requests waiting for a model on a node")
          .tags(NODE, gate.node(), MODEL, key, "priority", p.tag())
          .register(meters);
    }
  }

  private void recordWait(
      final String node,
      final String model,
      final Priority priority,
      final long nanos,
      final String outcome) {
    if (meters == null) return;
    Timer.builder("router.gate.wait")
        .description("Time spent waiting for a slot, by how the wait ended")
        .tags(NODE, node, MODEL, model, "priority", priority.tag(), "outcome", outcome)
        .register(meters)
        .record(nanos, TimeUnit.NANOSECONDS);
  }

  /**
   * A URL's {@code host:port} (port defaulted from the scheme), lower case; {@code null} for a
   * blank or unparseable URL.
   *
   * @param url the URL
   * @return its address
   */
  static @Nullable String address(final @Nullable String url) {
    if (url == null || url.isBlank()) return null;
    try {
      final URI uri = URI.create(url.strip());
      if (uri.getHost() == null) return null;
      final int port =
          uri.getPort() >= 0 ? uri.getPort() : "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
      return uri.getHost().toLowerCase(Locale.ROOT) + ':' + port;
    } catch (IllegalArgumentException e) {
      return null;
    }
  }
}
