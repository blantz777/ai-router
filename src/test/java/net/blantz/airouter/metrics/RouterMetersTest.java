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

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class RouterMetersTest {

  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

  @BeforeEach
  void add() {
    // Meters other tests left on the global registry would be copied in, tagged otherwise.
    Metrics.globalRegistry.clear();
    Metrics.addRegistry(registry);
  }

  @AfterEach
  void remove() {
    Metrics.removeRegistry(registry);
  }

  private double count(final String name, final String... tags) {
    final var c = registry.find(name).tags(tags).counter();
    return c == null ? 0 : c.count();
  }

  @Test
  @DisplayName("tool calls: counted by outcome and timed; a missing server is unknown")
  void tools() {
    RouterMeters.tool("web_search", "internal", true, TimeUnit.MILLISECONDS.toNanos(300));
    RouterMeters.tool("create_app", null, false, 5);
    assertThat(
            count("router.tool.calls", "tool", "web_search", "server", "internal", "outcome", "ok"))
        .isEqualTo(1);
    assertThat(
            count(
                "router.tool.calls", "tool", "create_app", "server", "unknown", "outcome", "error"))
        .isEqualTo(1);
    assertThat(
            registry
                .find("router.tool.duration")
                .tag("tool", "web_search")
                .timer()
                .totalTime(TimeUnit.MILLISECONDS))
        .isEqualTo(300);
  }

  @Test
  @DisplayName("skills, retrievals (empty ones counted), reranks and reindexes")
  void ragAndSkills() {
    RouterMeters.skill("increase-code-coverage");
    RouterMeters.skill(" ");
    RouterMeters.retrieval("documents", 3, 1_000);
    RouterMeters.retrieval("documents", 0, 1_000);
    RouterMeters.rerank("documents", 2_000);
    RouterMeters.reindex("Ai-router", true);
    RouterMeters.reindex("git-agent", false);

    assertThat(count("router.skills.injected", "skill", "increase-code-coverage")).isEqualTo(1);
    assertThat(count("router.skills.injected", "skill", "unknown")).isEqualTo(1);
    assertThat(registry.find("router.rag.retrieval.duration").timer().count()).isEqualTo(2);
    assertThat(registry.find("router.rag.chunks").summary().totalAmount()).isEqualTo(3);
    assertThat(count("router.rag.empty", "collection", "documents")).isEqualTo(1);
    assertThat(registry.find("router.rag.rerank.duration").timer().count()).isEqualTo(1);
    assertThat(count("router.codesearch.reindex", "repo", "Ai-router", "outcome", "ok"))
        .isEqualTo(1);
    assertThat(count("router.codesearch.reindex", "repo", "git-agent", "outcome", "error"))
        .isEqualTo(1);
  }

  @Test
  @DisplayName("cloud calls: counted by outcome; only a call that cost something adds to the cost")
  void cloud() {
    RouterMeters.cloudCall("Anthropic", "claude-sonnet-5-5", "ok", 0.007);
    RouterMeters.cloudCall("Anthropic", null, "refused", 0);
    assertThat(count("router.cloud.calls", "model", "claude-sonnet-5-5", "outcome", "ok"))
        .isEqualTo(1);
    assertThat(count("router.cloud.calls", "model", "unknown", "outcome", "refused")).isEqualTo(1);
    assertThat(count("router.cloud.cost.usd", "provider", "Anthropic")).isEqualTo(0.007);
  }

  @Test
  @DisplayName("a free cloud call adds no cost meter; a held tool call is counted")
  void freeCallAndHeldTool() {
    RouterMeters.cloudCall("Groq", "llama", "ok", 0);
    assertThat(registry.find("router.cloud.cost.usd").counter()).isNull();
    RouterMeters.toolHeld("create_app", null);
    assertThat(
            count(
                "router.tool.calls", "tool", "create_app", "server", "unknown", "outcome", "held"))
        .isEqualTo(1);
  }
}
