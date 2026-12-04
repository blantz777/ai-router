package com.lantz.airouter.cloud;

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
