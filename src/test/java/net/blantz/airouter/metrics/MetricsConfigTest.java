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
