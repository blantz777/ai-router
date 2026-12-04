package com.lantz.airouter.metrics;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class MetricsConfigTest {

  @Test
  @DisplayName("the filter, the task decorator, and the tracer hook")
  void beans() {
    final MetricsConfig config = new MetricsConfig();
    assertThat(config.clientTagFilter()).isNotNull();
    final String[] seen = new String[1];
    ClientTag.runAs(
        "curl",
        () -> config.clientTagDecorator().decorate(() -> seen[0] = ClientTag.current()).run());
    assertThat(seen[0]).isEqualTo("curl");
    final io.micrometer.tracing.test.simple.SimpleTracer tracer =
        new io.micrometer.tracing.test.simple.SimpleTracer();
    final org.springframework.beans.factory.support.StaticListableBeanFactory beans =
        new org.springframework.beans.factory.support.StaticListableBeanFactory();
    beans.addBean("tracer", tracer);
    config
        .spansTracer(beans.getBeanProvider(io.micrometer.tracing.Tracer.class))
        .afterSingletonsInstantiated();
    try (Spans.OpenSpan span = Spans.open("chat")) {
      assertThat(span).isNotNull();
    } finally {
      Spans.use(null);
    }
    assertThat(tracer.onlySpan().getName()).isEqualTo("chat");
  }
}
