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
package net.blantz.airouter.metrics;

import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.Timer;
import java.util.concurrent.TimeUnit;
import org.jspecify.annotations.Nullable;

/**
 * The router's own meters (Ai-router#1 phase D; docs/Observability_Plan.md in cluster-build, groups
 * 2, 4 and 5), on Micrometer's global registry like the older {@code airouter.*} counters, so the
 * places that see an event record it without a registry passed in. Prometheus shows them with
 * underscores ({@code router_tool_calls_total}, …).
 */
public final class RouterMeters {

  /** A tag value for something not known. */
  public static final String UNKNOWN = "unknown";

  private RouterMeters() {}

  /**
   * A tool call the router ran: {@code router.tool.calls{tool, server, outcome}} and {@code
   * router.tool.duration{tool, server}}.
   *
   * @param tool the tool's name
   * @param server its MCP server, or {@code internal}
   * @param ok whether it worked
   * @param nanos how long it took
   */
  public static void tool(
      final String tool, final @Nullable String server, final boolean ok, final long nanos) {
    final String t = orUnknown(tool);
    final String s = orUnknown(server);
    Metrics.counter("router.tool.calls", "tool", t, "server", s, "outcome", ok ? "ok" : "error")
        .increment();
    Timer.builder("router.tool.duration")
        .description("Tool calls the router ran")
        .tags("tool", t, "server", s)
        .register(Metrics.globalRegistry)
        .record(nanos, TimeUnit.NANOSECONDS);
  }

  /**
   * A model's tool call held for the user's confirmation instead of run (Ai-router#33): {@code
   * router.tool.calls{outcome="held"}}.
   *
   * @param tool the tool
   * @param server where it lives
   */
  public static void toolHeld(final String tool, final String server) {
    Metrics.counter(
            "router.tool.calls",
            "tool",
            orUnknown(tool),
            "server",
            orUnknown(server),
            "outcome",
            "held")
        .increment();
  }

  /**
   * A skill put into a prompt: {@code router.skills.injected{skill}}.
   *
   * @param skill its name
   */
  public static void skill(final String skill) {
    Metrics.counter("router.skills.injected", "skill", orUnknown(skill)).increment();
  }

  /**
   * A knowledge-base retrieval: {@code router.rag.retrieval.duration{collection}}, the chunks kept
   * ({@code router.rag.chunks{collection}}) and, when none, {@code router.rag.empty{collection}}.
   *
   * @param collection the Qdrant collection
   * @param kept chunks given to the model
   * @param nanos how long the search and rerank took
   */
  public static void retrieval(final String collection, final int kept, final long nanos) {
    final String c = orUnknown(collection);
    Timer.builder("router.rag.retrieval.duration")
        .description("Knowledge-base retrievals, search and rerank")
        .tag("collection", c)
        .register(Metrics.globalRegistry)
        .record(nanos, TimeUnit.NANOSECONDS);
    DistributionSummary.builder("router.rag.chunks")
        .description("Chunks a retrieval gave the model")
        .tag("collection", c)
        .register(Metrics.globalRegistry)
        .record(kept);
    if (kept == 0) Metrics.counter("router.rag.empty", "collection", c).increment();
  }

  /**
   * A rerank of retrieved chunks: {@code router.rag.rerank.duration{collection}}.
   *
   * @param collection the Qdrant collection
   * @param nanos how long the reranker took
   */
  public static void rerank(final String collection, final long nanos) {
    Timer.builder("router.rag.rerank.duration")
        .description("Reranker calls for knowledge-base retrievals")
        .tag("collection", orUnknown(collection))
        .register(Metrics.globalRegistry)
        .record(nanos, TimeUnit.NANOSECONDS);
  }

  /**
   * A code-search reindex of one repo: {@code router.codesearch.reindex{repo, outcome}}.
   *
   * @param repo the repo
   * @param ok whether it worked
   */
  public static void reindex(final String repo, final boolean ok) {
    Metrics.counter(
            "router.codesearch.reindex", "repo", orUnknown(repo), "outcome", ok ? "ok" : "error")
        .increment();
  }

  /**
   * A cloud call, or one the gate refused: {@code router.cloud.calls{provider, model, outcome}}
   * and, for one that ran, its cost in {@code router.cloud.cost.usd{provider}}.
   *
   * @param provider the provider
   * @param model the model, or {@code null} for a refused call
   * @param outcome {@code ok}, {@code error} or {@code refused}
   * @param costUsd what it cost
   */
  public static void cloudCall(
      final String provider,
      final @Nullable String model,
      final String outcome,
      final double costUsd) {
    final String p = orUnknown(provider);
    Metrics.counter(
            "router.cloud.calls", "provider", p, "model", orUnknown(model), "outcome", outcome)
        .increment();
    if (costUsd > 0) Metrics.counter("router.cloud.cost.usd", "provider", p).increment(costUsd);
  }

  /**
   * A tag value, {@value #UNKNOWN} for a missing one.
   *
   * @param value the value
   * @return it, or {@value #UNKNOWN} when null or blank
   */
  public static String orUnknown(final @Nullable String value) {
    return value == null || value.isBlank() ? UNKNOWN : value;
  }
}
