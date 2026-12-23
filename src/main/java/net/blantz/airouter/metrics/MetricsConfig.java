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
}
