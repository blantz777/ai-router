package com.lantz.airouter.metrics;

import com.lantz.airouter.cloud.CloudGate;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.binder.MeterBinder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.TaskDecorator;

/** The pieces the router's metrics need from Spring (Ai-router#1 phase D). */
@Configuration
public class MetricsConfig {

  /** Creates the configuration (Spring does). */
  public MetricsConfig() {
    // nothing to set up
  }

  /**
   * Holds each request's client tag ({@code router.chat.*{client}}).
   *
   * @return the filter
   */
  @Bean
  public ClientTag.Filter clientTagFilter() {
    return new ClientTag.Filter();
  }

  /**
   * Carries the client tag into Spring's task executor, which runs Ollama's NDJSON streams (Spring
   * Boot applies a single {@link TaskDecorator} bean to it).
   *
   * @return the decorator
   */
  @Bean
  public TaskDecorator clientTagDecorator() {
    return ClientTag.decorator();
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
