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

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jspecify.annotations.Nullable;

/**
 * The router's own trace spans (Ai-router#1 phase G; cluster-build docs/Observability_Plan.md):
 * {@code chat} around each request, with {@code gate.wait}, {@code model.call}, {@code
 * rag.retrieval}, {@code rag.rerank} and {@code tool.call} under it. Spring's HTTP server span is
 * the request's root; the spans go to Tempo with the rest (cluster.properties).
 *
 * <p>Static like {@link RouterMeters}, so the places that see a step record it without a tracer
 * passed in. {@link MetricsConfig} hands it Spring's {@link Tracer}; until then (and in tests) it
 * is {@link Tracer#NOOP}. Spans made here have no meters: the steps' metrics are {@link
 * RouterMeters}'.
 */
public final class Spans {

  private static volatile Tracer tracer = Tracer.NOOP;

  private Spans() {}

  /**
   * Sets the tracer the spans come from.
   *
   * @param t Spring's tracer, or {@code null} for none
   */
  public static void use(final @Nullable Tracer t) {
    tracer = t == null ? Tracer.NOOP : t;
  }

  /**
   * Starts a span under the current one and makes it current on this thread until it is closed: for
   * a step that runs on this thread (use it in try-with-resources).
   *
   * @param name the span's name
   * @param tags key, value, key, value, … (a {@code null} value is left out)
   * @return the open span
   */
  public static OpenSpan open(final String name, final @Nullable String... tags) {
    final Span span = started(name, tags);
    return new OpenSpan(span, tracer.withSpan(span));
  }

  /**
   * Starts a span under the current one without making it current: for a step that ends later,
   * possibly on another thread (a model call whose stream another thread reads).
   *
   * @param name the span's name
   * @param tags key, value, key, value, … (a {@code null} value is left out)
   * @return the started span
   */
  public static OpenSpan start(final String name, final @Nullable String... tags) {
    return new OpenSpan(started(name, tags), null);
  }

  /**
   * Tags the current span, if there is one.
   *
   * @param key the tag
   * @param value its value ({@code null}: nothing)
   */
  public static void tag(final String key, final @Nullable String value) {
    final Span span = tracer.currentSpan();
    if (span != null && value != null) span.tag(key, value);
  }

  /**
   * Adds an event to the current span, if there is one.
   *
   * @param name what happened
   */
  public static void event(final String name) {
    final Span span = tracer.currentSpan();
    if (span != null) span.event(name);
  }

  /**
   * Work handed to another thread, run there under this thread's current span, so the spans it
   * opens (a gate wait, a model call) stay under the request instead of starting traces of their
   * own.
   *
   * @param work the work
   * @param <T> its result
   * @return the work, carrying the current span; {@code work} itself when there is none
   */
  public static <T> java.util.function.Supplier<T> carrying(
      final java.util.function.Supplier<T> work) {
    final Span parent = tracer.currentSpan();
    if (parent == null) return work;
    return () -> {
      try (Tracer.SpanInScope ignored = tracer.withSpan(parent)) {
        return work.get();
      }
    };
  }

  /**
   * The span current on this thread.
   *
   * @return it, or {@code null}
   */
  public static @Nullable Span current() {
    return tracer.currentSpan();
  }

  private static Span started(final String name, final @Nullable String... tags) {
    // A thread running part of a request's LangChain4j invocation (a streamed answer's tool call
    // or follow-up model call) has no current span; it opens its spans under the request's.
    final Span parent =
        tracer.currentSpan() == null
            ? net.blantz.airouter.feedback.RequestTrace.invocationSpan()
            : null;
    final Span span =
        Objects.requireNonNull(parent == null ? tracer.nextSpan() : tracer.nextSpan(parent))
            .name(name);
    for (int i = 0; i + 1 < tags.length; i += 2) {
      if (tags[i + 1] != null) span.tag(tags[i], tags[i + 1]);
    }
    return span.start();
  }

  /** A started span; ended once, by the first {@link #close}. */
  public static final class OpenSpan implements AutoCloseable {
    private final Span span;
    private final Tracer.@Nullable SpanInScope scope;
    private final AtomicBoolean ended = new AtomicBoolean();

    OpenSpan(final Span span, final Tracer.@Nullable SpanInScope scope) {
      this.span = span;
      this.scope = scope;
    }

    /**
     * Tags the span.
     *
     * @param key the tag
     * @param value its value ({@code null}: nothing)
     * @return this span
     */
    public OpenSpan tag(final String key, final @Nullable String value) {
      if (value != null) span.tag(key, value);
      return this;
    }

    /**
     * Tags the span with a number.
     *
     * @param key the tag
     * @param value its value
     * @return this span
     */
    public OpenSpan tag(final String key, final long value) {
      span.tag(key, value);
      return this;
    }

    /**
     * Adds an event at this moment.
     *
     * @param name what happened
     * @return this span
     */
    public OpenSpan event(final String name) {
      span.event(name);
      return this;
    }

    /**
     * Marks the span failed.
     *
     * @param e the failure
     * @return this span
     */
    public OpenSpan error(final Throwable e) {
      span.error(e);
      return this;
    }

    /** Ends the span (and leaves its scope, for {@link Spans#open}); later calls do nothing. */
    @Override
    public void close() {
      if (!ended.compareAndSet(false, true)) return;
      if (scope != null) scope.close();
      span.end();
    }
  }
}
