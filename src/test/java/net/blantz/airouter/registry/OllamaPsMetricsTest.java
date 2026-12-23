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

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import net.blantz.airouter.gate.GateProperties;
import net.blantz.airouter.gate.NodeGates;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class OllamaPsMetricsTest {

  private static final String ULTRA64 = "http://10.0.1.246:11434";
  private final ObjectMapper mapper = new ObjectMapper();
  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

  private OllamaPsMetrics metrics() {
    final GateProperties p = new GateProperties();
    final GateProperties.OllamaNode n = new GateProperties.OllamaNode();
    n.setUrl(ULTRA64);
    p.getOllama().put("ultra64", n);
    return new OllamaPsMetrics(new NodeGates(p, null), registry);
  }

  private JsonNode ps(final String... models) throws Exception {
    final StringBuilder sb = new StringBuilder("{\"models\":[");
    for (int i = 0; i < models.length; i++) {
      final String[] m = models[i].split("@");
      if (i > 0) sb.append(',');
      sb.append("{\"name\":\"")
          .append(m[0])
          .append("\",\"size\":1000,\"context_length\":")
          .append(m[1])
          .append('}');
    }
    return mapper.readTree(sb.append("]}").toString());
  }

  private double loads(final String model) {
    final var c = registry.find("ollama.model.loads").tag("model", model).counter();
    return c == null ? 0 : c.count();
  }

  private Gauge loaded(final String model) {
    return registry.find("ollama.model.loaded").tag("model", model).gauge();
  }

  @Test
  @DisplayName("loaded models are gauged; a new model or a changed context is a load")
  void loads() throws Exception {
    final OllamaPsMetrics m = metrics();
    m.seen(ULTRA64, ps("plan@32768", "code@32768"));
    // The first answer after startup counts no loads.
    assertThat(loads("plan")).isZero();
    assertThat(loaded("plan").value()).isEqualTo(1000);
    assertThat(loaded("plan").getId().getTag("num_ctx")).isEqualTo("32768");
    assertThat(loaded("plan").getId().getTag("node")).isEqualTo("ultra64");
    assertThat(registry.find("ollama.up").tag("node", "ultra64").gauge().value()).isEqualTo(1);

    m.seen(ULTRA64, ps("plan@8192", "code@32768", "vision@4096"));
    assertThat(loads("plan")).isEqualTo(1);
    assertThat(loads("code")).isZero();
    assertThat(loads("vision")).isEqualTo(1);
    assertThat(registry.find("ollama.model.loaded").tag("num_ctx", "32768").gauges()).hasSize(1);

    m.missed(ULTRA64);
    assertThat(registry.find("ollama.up").tag("node", "ultra64").gauge().value()).isZero();
    assertThat(loaded("plan")).isNull();
    m.missed(ULTRA64);
    assertThat(registry.find("ollama.up").gauges()).hasSize(1);
  }

  @Test
  @DisplayName("a node without a gate is named by its host, or by the URL itself")
  void nodeNames() {
    final OllamaPsMetrics m = metrics();
    assertThat(m.nodeOf(ULTRA64 + "/api/ps")).isEqualTo("ultra64");
    assertThat(m.nodeOf("http://studio.local:11434")).isEqualTo("studio.local");
    assertThat(m.nodeOf("not a url")).isEqualTo("not a url");
    assertThat(m.nodeOf("mailto:x")).isEqualTo("mailto:x");
  }

  @Test
  @DisplayName("a miss from a node with nothing loaded leaves the other nodes' gauges alone")
  void missWithNothingLoaded() throws Exception {
    final OllamaPsMetrics m = metrics();
    m.seen(ULTRA64, ps("plan@32768"));
    final Gauge plan = loaded("plan");
    m.missed("http://studio.local:11434");
    assertThat(loaded("plan")).isSameAs(plan);
    assertThat(registry.find("ollama.up").tag("node", "studio.local").gauge().value()).isZero();
  }

  @Test
  @DisplayName("the Ollama metrics register on the global registry")
  void ollamaOnGlobal() {
    assertThat(new OllamaPsMetrics(NodeGates.ungated()).nodeOf("http://h:1")).isEqualTo("h");
  }
}
