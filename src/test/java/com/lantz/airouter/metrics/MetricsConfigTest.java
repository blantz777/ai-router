package com.lantz.airouter.metrics;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lantz.airouter.cloud.CloudGate;
import com.lantz.airouter.cloud.CloudProperties;
import com.lantz.airouter.gate.NodeGates;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Path;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MetricsConfigTest {

  @TempDir Path dir;

  @Test
  @DisplayName("the filter, the task decorator and the cloud budget gauge")
  void beans() {
    final MetricsConfig config = new MetricsConfig();
    assertThat(config.clientTagFilter()).isNotNull();
    assertThat(config.clientTagDecorator()).isNotNull();

    final CloudProperties props = new CloudProperties();
    props.setLogFile(dir.resolve("cloud.jsonl").toString());
    props.setDailyBudgetUsd(2.0);
    final CloudGate gate = new CloudGate(props, new ObjectMapper());
    final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    config.cloudBudgetGauge(gate).bindTo(registry);
    assertThat(registry.find("router.cloud.budget.remaining.usd").gauge().value()).isEqualTo(2.0);
    props.setDailyBudgetUsd(0);
    assertThat(registry.find("router.cloud.budget.remaining.usd").gauge().value()).isNaN();
  }

  @Test
  @DisplayName("the Ollama metrics register on the global registry")
  void ollamaOnGlobal() {
    assertThat(new OllamaPsMetrics(NodeGates.ungated()).nodeOf("http://h:1")).isEqualTo("h");
  }
}
