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

import io.micrometer.tracing.test.simple.SimpleSpan;
import io.micrometer.tracing.test.simple.SimpleTracer;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class SpansTest {

  private final SimpleTracer tracer = new SimpleTracer();

  @BeforeEach
  void use() {
    Spans.use(tracer);
  }

  @AfterEach
  void reset() {
    Spans.use(null);
  }

  @Test
  @DisplayName("open: a current span with its tags, events and error, ended once")
  void open() {
    final RuntimeException boom = new IllegalStateException("boom");
    final Spans.OpenSpan span = Spans.open("chat", "route", "rag", "model", null);
    assertThat(tracer.currentSpan()).isNotNull();
    span.tag("node", "ultra64").tag("absent", null).tag("tokens", 42).event("first text");
    Spans.tag("skill", "coverage");
    Spans.tag("none", null);
    Spans.event("cloud refused: groq");
    span.error(boom);
    span.close();
    span.close();

    final SimpleSpan done = tracer.onlySpan();
    assertThat(done.getName()).isEqualTo("chat");
    assertThat(done.getTags())
        .containsEntry("route", "rag")
        .containsEntry("node", "ultra64")
        .containsEntry("tokens", "42")
        .containsEntry("skill", "coverage")
        .doesNotContainKeys("model", "absent", "none");
    assertThat(done.getEvents())
        .extracting(Map.Entry::getValue)
        .containsExactly("first text", "cloud refused: groq");
    assertThat(done.getError()).isSameAs(boom);
    assertThat(done.getEndTimestamp()).isAfter(java.time.Instant.EPOCH);
    assertThat(tracer.currentSpan()).isNull();
  }

  @Test
  @DisplayName("start: a span that isn't made current, ended by its close")
  void start() {
    final Spans.OpenSpan call = Spans.start("model.call", "node", "m2max", "odd");
    assertThat(tracer.currentSpan()).isNull();
    call.close();
    final SimpleSpan done = tracer.onlySpan();
    assertThat(done.getName()).isEqualTo("model.call");
    assertThat(done.getTags()).containsOnly(Map.entry("node", "m2max"));
  }

  @Test
  @DisplayName("without a tracer (or a current span) nothing is recorded")
  void noop() {
    Spans.tag("skill", "x");
    Spans.event("x");
    Spans.use(null);
    try (Spans.OpenSpan span = Spans.open("chat")) {
      span.tag("a", "b").event("e");
    }
    assertThat(tracer.getSpans()).isEmpty();
  }

  @Test
  @DisplayName("carrying: work on another thread opens its spans under the caller's span")
  void carrying() throws Exception {
    final java.util.function.Supplier<String> none = () -> "x";
    assertThat(Spans.carrying(none)).isSameAs(none);
    final java.util.concurrent.atomic.AtomicReference<String> parentSeen =
        new java.util.concurrent.atomic.AtomicReference<>();
    try (Spans.OpenSpan chat = Spans.open("chat")) {
      final String parentId = tracer.currentSpan().context().spanId();
      final java.util.function.Supplier<String> work =
          Spans.carrying(
              () -> {
                parentSeen.set(tracer.currentSpan().context().spanId());
                return "done";
              });
      assertThat(java.util.concurrent.CompletableFuture.supplyAsync(work, Runnable::run).get())
          .isEqualTo("done");
      parentSeen.set(null);
      final Thread t =
          Thread.ofPlatform()
              .start(
                  () -> {
                    final String unused = work.get(); // only its side effect matters here
                  });
      t.join();
      assertThat(parentSeen.get()).isEqualTo(parentId);
    }
  }

  @Test
  @DisplayName(
      "a thread inside a request's LangChain4j invocation opens its spans under the request's")
  void underTheInvocationsSpan() throws Exception {
    final java.util.UUID id = java.util.UUID.randomUUID();
    final String[] ids = new String[4];
    net.blantz.airouter.feedback.RequestTrace.during(
        null,
        "s",
        "OPENAI",
        "brainiac",
        () -> {
          try (Spans.OpenSpan chat = Spans.open("chat")) {
            ids[0] = Spans.current().context().spanId();
            net.blantz.airouter.feedback.RequestTrace.invocation(id, Spans.current());
            final Thread t =
                Thread.ofPlatform()
                    .start(
                        () ->
                            dev.langchain4j.internal.CurrentInvocation.callWithId(
                                id,
                                () -> {
                                  try (Spans.OpenSpan tool = Spans.open("tool.call")) {
                                    ids[1] = tracer.currentSpan().context().parentId();
                                    final String toolId = tracer.currentSpan().context().spanId();
                                    // A span current on this thread wins over the invocation's.
                                    try (Spans.OpenSpan inner = Spans.open("inner")) {
                                      ids[3] =
                                          toolId.equals(tracer.currentSpan().context().parentId())
                                              ? "under tool"
                                              : "elsewhere";
                                    }
                                  }
                                  return null;
                                }));
            try {
              t.join();
            } catch (InterruptedException e) {
              throw new IllegalStateException(e);
            }
          }
        });
    // Outside any invocation a span is a root.
    try (Spans.OpenSpan root = Spans.open("alone")) {
      ids[2] = tracer.currentSpan().context().parentId();
    }
    assertThat(ids[1]).isEqualTo(ids[0]);
    assertThat(ids[2]).isNullOrEmpty();
    assertThat(ids[3]).isEqualTo("under tool");
  }

  @Test
  @DisplayName("close ends the span and leaves its scope only once")
  void closeOnce() {
    final io.micrometer.tracing.Span span =
        org.mockito.Mockito.mock(io.micrometer.tracing.Span.class);
    final io.micrometer.tracing.Tracer.SpanInScope scope =
        org.mockito.Mockito.mock(io.micrometer.tracing.Tracer.SpanInScope.class);
    final Spans.OpenSpan open = new Spans.OpenSpan(span, scope);
    open.close();
    open.close();
    org.mockito.Mockito.verify(span, org.mockito.Mockito.times(1)).end();
    org.mockito.Mockito.verify(scope, org.mockito.Mockito.times(1)).close();
  }
}
