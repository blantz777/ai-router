package com.lantz.airouter.metrics;

import com.lantz.airouter.cloud.CloudGate;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.binder.MeterBinder;
import io.micrometer.tracing.Tracer;
import io.opentelemetry.context.Context;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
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
   * Carries the client tag and the current trace into Spring's task executor, which runs Ollama's
   * NDJSON streams (Spring Boot applies a single {@link TaskDecorator} bean to it).
   *
   * @return the decorator
   */
  @Bean
  public TaskDecorator clientTagDecorator() {
    final TaskDecorator tag = ClientTag.decorator();
    // Ai-router#1 phase G: the trace too, so a stream's spans stay under its request.
    return runnable -> Context.current().wrap(tag.decorate(runnable));
  }

  /**
   * Hands {@link Spans} Spring's tracer once the context is up (none: spans are no-ops).
   *
   * @param tracer the tracer, if tracing is configured
   * @return the hook
   */
  @Bean
  public SmartInitializingSingleton spansTracer(final ObjectProvider<Tracer> tracer) {
    return () -> Spans.use(tracer.getIfAvailable());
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
