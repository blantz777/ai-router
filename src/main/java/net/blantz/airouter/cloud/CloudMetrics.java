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

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.binder.MeterBinder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** The cloud gate's metrics. */
@Configuration
public class CloudMetrics {

  /** Creates the configuration (Spring does). */
  public CloudMetrics() {
    // nothing to set up
  }

  /**
   * {@code router.cloud.budget.remaining.usd}: today's cloud budget left (NaN with no cap).
   *
   * @param gate the cloud gate
   * @return the binder
   */
  @Bean
  public MeterBinder cloudBudgetGauge(final CloudGate gate) {
    return registry ->
        Gauge.builder("router.cloud.budget.remaining.usd", gate, CloudGate::remainingUsd)
            .description("Today's cloud budget left, in US dollars")
            .register(registry);
  }
}
