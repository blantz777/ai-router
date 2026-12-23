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
package net.blantz.airouter.cloud;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Path;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CloudMetricsTest {

  @TempDir Path dir;

  @Test
  @DisplayName("the cloud budget gauge")
  void budgetGauge() {
    final CloudMetrics config = new CloudMetrics();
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
}
