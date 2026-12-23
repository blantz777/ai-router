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
package net.blantz.airouter.service;

import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.Timer;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import net.blantz.airouter.cloud.CloudBlockedException;
import net.blantz.airouter.feedback.RequestTrace;
import net.blantz.airouter.metrics.ClientTag;
import net.blantz.airouter.metrics.RouterMeters;
import net.blantz.airouter.metrics.Spans;
import net.blantz.protocol.backend.ChatEvent;
import net.blantz.protocol.backend.ChatRequest;
import net.blantz.protocol.backend.ChatSink;
import net.blantz.protocol.backend.ClientDisconnectedException;
import org.jspecify.annotations.Nullable;

/**
 * Chat metrics, one set per {@code ClusterService.chat} (group 2 of the observability plan):
 *
 * <ul>
 *   <li>{@code router.chat.requests} and {@code router.chat.duration} (timer), tagged {@code route,
 *       model, node, protocol, client, stream, outcome} (ok / error / cancelled / refused);
 *   <li>{@code router.chat.ttft}: time to the first text, same tags without {@code outcome};
 *   <li>{@code router.chat.tokens.in} / {@code .out} (counters) and {@code
 *       router.chat.tokens.per.second}, from the answer's {@code Done} (Ollama's counts).
 * </ul>
 *
 * Route, model and node are what {@link RequestTrace} saw on the request's thread ({@value
 * RouterMeters#UNKNOWN} when the work ran elsewhere); the client is {@link ClientTag}'s, or {@code
 * spock} for a request carrying {@code metadata.request_id} (only Spock sends one).
 */
public final class ChatMetrics {

  /** How deep {@link #outcomeOf} looks into a failure's causes. */
  private static final int MAX_CAUSES = 16;

  private ChatMetrics() {}

  /**
   * Answers a request through a metered sink and records it.
   *
   * @param request the request
   * @param sink where the answer goes
   * @param call answers the request into the sink it is given
   */
  public static void run(
      final ChatRequest request, final ChatSink sink, final Consumer<ChatSink> call) {
    run(request, sink, call, System::nanoTime);
  }

  static void run(
      final ChatRequest request,
      final ChatSink sink,
      final Consumer<ChatSink> call,
      final LongSupplier clock) {
    // Ai-router#1 phase G: the request's span; the gate, model, RAG and tool spans go under it.
    try (Spans.OpenSpan span =
        Spans.open(
            "chat",
            "protocol",
            request.protocol().name().toLowerCase(Locale.ROOT),
            "stream",
            Boolean.toString(request.stream()),
            "client",
            clientOf(request),
            "request_id",
            requestId(request))) {
      final Metered metered = new Metered(sink, clock, span);
      String outcome = "ok";
      try {
        call.accept(metered);
        if (metered.failed) outcome = "error";
      } catch (RuntimeException | Error e) {
        outcome = outcomeOf(e);
        span.error(e);
        throw e;
      } finally {
        record(request, metered, outcome, clock.getAsLong());
        tagSpan(span, metered, outcome);
      }
    }
  }

  /** What the request turned out to be, on its span (from {@link RequestTrace}, like the tags). */
  private static void tagSpan(final Spans.OpenSpan span, final Metered m, final String outcome) {
    final RequestTrace.Seen seen = RequestTrace.seen();
    span.tag("route", seen.route()).tag("model", seen.model()).tag("node", seen.node());
    span.tag("outcome", outcome);
    if (m.tokensIn != null) span.tag("tokens.in", m.tokensIn);
    if (m.tokensOut != null) span.tag("tokens.out", m.tokensOut);
  }

  /** Spock's {@code metadata.request_id}, or {@code null}. */
  static @Nullable String requestId(final ChatRequest request) {
    if (request.rawBody() == null) return null;
    final var id = request.rawBody().path("metadata").path("request_id");
    return id.isTextual() && !id.asText().isBlank() ? id.asText() : null;
  }

  /** The outcome of a request that threw. */
  static String outcomeOf(final Throwable e) {
    Throwable t = e;
    for (int depth = 0; t != null && depth < MAX_CAUSES; depth++, t = t.getCause()) {
      if (t instanceof ClientDisconnectedException) return "cancelled";
      if (t instanceof CloudBlockedException) return "refused";
    }
    return "error";
  }

  /**
   * The client tag for a request.
   *
   * @param request the request
   * @return {@code spock} when it carries {@code metadata.request_id}, else {@link
   *     ClientTag#current()}
   */
  static String clientOf(final ChatRequest request) {
    return requestId(request) != null ? "spock" : ClientTag.current();
  }

  private static void record(
      final ChatRequest request, final Metered m, final String outcome, final long end) {
    final RequestTrace.Seen seen = RequestTrace.seen();
    final Tags tags =
        Tags.of(
            "route", RouterMeters.orUnknown(seen.route()),
            "model", RouterMeters.orUnknown(seen.model()),
            "node", RouterMeters.orUnknown(seen.node()),
            "protocol", request.protocol().name().toLowerCase(Locale.ROOT),
            "client", clientOf(request),
            "stream", Boolean.toString(request.stream()));
    Metrics.counter("router.chat.requests", tags.and("outcome", outcome)).increment();
    Timer.builder("router.chat.duration")
        .description("Chat requests, start to last byte")
        .tags(tags.and("outcome", outcome))
        .register(Metrics.globalRegistry)
        .record(end - m.start, TimeUnit.NANOSECONDS);
    if (m.firstText >= 0) {
      Timer.builder("router.chat.ttft")
          .description("Time to the first text of an answer")
          .tags(tags)
          .register(Metrics.globalRegistry)
          .record(m.firstText - m.start, TimeUnit.NANOSECONDS);
    }
    if (m.tokensIn != null && m.tokensIn > 0) {
      Metrics.counter("router.chat.tokens.in", tags).increment(m.tokensIn);
    }
    if (m.tokensOut != null && m.tokensOut > 0) {
      Metrics.counter("router.chat.tokens.out", tags).increment(m.tokensOut);
      if (m.firstText >= 0 && end > m.firstText) {
        DistributionSummary.builder("router.chat.tokens.per.second")
            .description("Output tokens per second after the first text")
            .tags(tags)
            .register(Metrics.globalRegistry)
            .record(m.tokensOut * 1e9 / (end - m.firstText));
      }
    }
  }

  /** Passes the answer on, noting its first text, token counts and errors. */
  private static final class Metered implements ChatSink {
    private final ChatSink sink;
    private final LongSupplier clock;
    private final Spans.OpenSpan span;
    private final long start;
    private long firstText = -1;
    private @Nullable Integer tokensIn;
    private @Nullable Integer tokensOut;
    private boolean failed;

    Metered(final ChatSink sink, final LongSupplier clock, final Spans.OpenSpan span) {
      this.sink = sink;
      this.clock = clock;
      this.span = span;
      this.start = clock.getAsLong();
    }

    @Override
    public void accept(final ChatEvent event) {
      switch (event) {
        case ChatEvent.Text t -> {
          if (firstText < 0 && !t.text().isEmpty()) {
            firstText = clock.getAsLong();
            span.event("first text");
          }
        }
        case ChatEvent.Done d -> {
          tokensIn = d.inputTokens();
          tokensOut = d.outputTokens();
        }
        case ChatEvent.ToolCalls c -> {
          if (firstText < 0) {
            firstText = clock.getAsLong();
            span.event("first tool call");
          }
          tokensIn = c.inputTokens();
          tokensOut = c.outputTokens();
        }
        case ChatEvent.Error _ -> failed = true;
        default -> {}
      }
      sink.accept(event);
    }
  }
}
