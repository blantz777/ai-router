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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import net.blantz.airouter.cloud.CloudBlockedException;
import net.blantz.airouter.feedback.RequestTrace;
import net.blantz.airouter.metrics.ClientTag;
import net.blantz.airouter.metrics.Spans;
import net.blantz.protocol.backend.ChatEvent;
import net.blantz.protocol.backend.ChatRequest;
import net.blantz.protocol.backend.ClientDisconnectedException;
import net.blantz.protocol.backend.Protocol;
import net.blantz.protocol.backend.ToolCall;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ChatMetricsTest {

  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final ObjectMapper mapper = new ObjectMapper();
  private final AtomicLong now = new AtomicLong();
  private final LongSupplier clock = now::get;

  @BeforeEach
  void add() {
    // Meters other tests left on the global registry would be copied in, tagged otherwise.
    Metrics.globalRegistry.clear();
    Metrics.addRegistry(registry);
  }

  @AfterEach
  void remove() {
    Metrics.removeRegistry(registry);
  }

  private static ChatRequest request(final Protocol protocol, final boolean stream) {
    return ChatRequest.builder(protocol, "hi").stream(stream).build();
  }

  private double requests(final String outcome) {
    return registry.find("router.chat.requests").tag("outcome", outcome).counters().stream()
        .mapToDouble(io.micrometer.core.instrument.Counter::count)
        .sum();
  }

  @Test
  @DisplayName("a streamed answer: route, model and node from the trace; TTFT, tokens and rate")
  void streamed() {
    final List<ChatEvent> out = new ArrayList<>();
    RequestTrace.during(
        null,
        "s",
        "OLLAMA",
        "fast",
        () ->
            ClientTag.runAs(
                "claude-code",
                () ->
                    ChatMetrics.run(
                        request(Protocol.ANTHROPIC, true),
                        out::add,
                        sink -> {
                          RequestTrace.route("fast-stream");
                          RequestTrace.model("qwen3.5:4b");
                          RequestTrace.node("ultra128");
                          now.set(TimeUnit.MILLISECONDS.toNanos(10));
                          sink.text("");
                          sink.progress("working");
                          now.set(TimeUnit.MILLISECONDS.toNanos(200));
                          sink.text("Hello");
                          sink.text(" there");
                          now.set(TimeUnit.MILLISECONDS.toNanos(1200));
                          sink.accept(new ChatEvent.Done(50, 300));
                        },
                        clock)));

    assertThat(out).hasSize(5);
    final Timer duration =
        registry
            .find("router.chat.duration")
            .tags(
                "route", "fast-stream",
                "model", "qwen3.5:4b",
                "node", "ultra128",
                "protocol", "anthropic",
                "client", "claude-code",
                "stream", "true",
                "outcome", "ok")
            .timer();
    assertThat(duration).isNotNull();
    assertThat(duration.totalTime(TimeUnit.MILLISECONDS)).isEqualTo(1200);
    assertThat(registry.find("router.chat.ttft").timer().totalTime(TimeUnit.MILLISECONDS))
        .isEqualTo(200);
    assertThat(registry.find("router.chat.tokens.in").counter().count()).isEqualTo(300);
    assertThat(registry.find("router.chat.tokens.out").counter().count()).isEqualTo(50);
    // 50 tokens in the 1 s after the first text.
    assertThat(registry.find("router.chat.tokens.per.second").summary().mean()).isEqualTo(50);
  }

  @Test
  @DisplayName("outside a trace everything is unknown; no text, no TTFT; Spock by its request id")
  void unknownAndSpock() throws Exception {
    final ChatRequest spock =
        ChatRequest.builder(Protocol.OPENAI, "hi")
            .rawBody(mapper.readTree("{\"metadata\":{\"request_id\":\"r1\"}}"))
            .build();
    ChatMetrics.run(spock, e -> {}, sink -> sink.accept(new ChatEvent.Done(0, null)), clock);
    assertThat(
            registry
                .find("router.chat.requests")
                .tags("route", "unknown", "model", "unknown", "node", "unknown")
                .tags("client", "spock", "stream", "false", "protocol", "openai")
                .counter())
        .isNotNull();
    assertThat(registry.find("router.chat.ttft").timer()).isNull();
    assertThat(registry.find("router.chat.tokens.in").counter()).isNull();
    assertThat(registry.find("router.chat.tokens.out").counter()).isNull();

    final ChatRequest blankId =
        ChatRequest.builder(Protocol.OPENAI, "hi")
            .rawBody(mapper.readTree("{\"metadata\":{\"request_id\":\" \"}}"))
            .build();
    assertThat(ChatMetrics.clientOf(blankId)).isEqualTo(ClientTag.NONE);
    final ChatRequest numberId =
        ChatRequest.builder(Protocol.OPENAI, "hi")
            .rawBody(mapper.readTree("{\"metadata\":{\"request_id\":7}}"))
            .build();
    assertThat(ChatMetrics.clientOf(numberId)).isEqualTo(ClientTag.NONE);
  }

  @Test
  @DisplayName("native tool calls count as the first output and carry the token counts")
  void toolCalls() {
    ChatMetrics.run(
        request(Protocol.OPENAI, true),
        e -> {},
        sink -> {
          now.set(TimeUnit.MILLISECONDS.toNanos(100));
          sink.accept(new ChatEvent.ToolCalls(List.<ToolCall>of(), 10, 20));
          sink.accept(new ChatEvent.ToolCalls(List.<ToolCall>of(), 12, 20));
        },
        clock);
    assertThat(registry.find("router.chat.ttft").timer().totalTime(TimeUnit.MILLISECONDS))
        .isEqualTo(100);
    assertThat(registry.find("router.chat.tokens.out").counter().count()).isEqualTo(12);
    // The answer ended at its first output: no rate.
    assertThat(registry.find("router.chat.tokens.per.second").summary()).isNull();
  }

  @Test
  @DisplayName("tokens out without any text: no rate")
  void tokensWithoutText() {
    ChatMetrics.run(
        request(Protocol.OLLAMA, false),
        e -> {},
        sink -> sink.accept(new ChatEvent.Done(5, null)),
        clock);
    assertThat(registry.find("router.chat.tokens.out").counter().count()).isEqualTo(5);
    assertThat(registry.find("router.chat.tokens.per.second").summary()).isNull();
  }

  @Test
  @DisplayName("outcomes: an error event, a gone client, a refused cloud call, a failure")
  void outcomes() {
    ChatMetrics.run(
        request(Protocol.GEMINI, false), e -> {}, sink -> sink.accept(new ChatEvent.Error("x")));
    assertThat(requests("error")).isEqualTo(1);

    assertThatThrownBy(
            () ->
                ChatMetrics.run(
                    request(Protocol.OPENAI, true),
                    e -> {},
                    sink -> {
                      throw new IllegalStateException(new ClientDisconnectedException(null));
                    }))
        .isInstanceOf(IllegalStateException.class);
    assertThat(requests("cancelled")).isEqualTo(1);

    assertThatThrownBy(
            () ->
                ChatMetrics.run(
                    request(Protocol.OPENAI, false),
                    e -> {},
                    sink -> {
                      throw new CloudBlockedException("anthropic was not called: budget spent");
                    }))
        .isInstanceOf(CloudBlockedException.class);
    assertThat(requests("refused")).isEqualTo(1);

    assertThatThrownBy(
            () ->
                ChatMetrics.run(
                    request(Protocol.OPENAI, false),
                    e -> {},
                    sink -> {
                      throw new AssertionError("boom");
                    }))
        .isInstanceOf(AssertionError.class);
    assertThat(requests("error")).isEqualTo(2);
  }

  @Test
  @DisplayName("an exception that is its own cause doesn't loop")
  void selfCause() {
    final RuntimeException loop =
        new RuntimeException("loop") {
          @Override
          public synchronized Throwable getCause() {
            return this;
          }
        };
    assertThat(ChatMetrics.outcomeOf(loop)).isEqualTo("error");
  }

  @Test
  @DisplayName("the request's span: tags, first-text and tool-call events, the error")
  void span() throws Exception {
    final io.micrometer.tracing.test.simple.SimpleTracer tracer =
        new io.micrometer.tracing.test.simple.SimpleTracer();
    Spans.use(tracer);
    try {
      final ChatRequest spock =
          ChatRequest.builder(Protocol.OPENAI, "hi")
              .rawBody(mapper.readTree("{\"metadata\":{\"request_id\":\"r9\"}}"))
              .build();
      RequestTrace.during(
          null,
          "s",
          "OPENAI",
          "auto",
          () ->
              ChatMetrics.run(
                  spock,
                  e -> {},
                  sink -> {
                    RequestTrace.route("rag");
                    RequestTrace.model("qwen3.5:4b");
                    RequestTrace.node("ultra128");
                    sink.text("Hi");
                    sink.accept(new ChatEvent.Done(7, 11));
                  },
                  clock));
      final io.micrometer.tracing.test.simple.SimpleSpan chat = tracer.onlySpan();
      assertThat(chat.getName()).isEqualTo("chat");
      assertThat(chat.getTags())
          .containsEntry("request_id", "r9")
          .containsEntry("client", "spock")
          .containsEntry("route", "rag")
          .containsEntry("node", "ultra128")
          .containsEntry("outcome", "ok")
          .containsEntry("tokens.in", "11")
          .containsEntry("tokens.out", "7");
      assertThat(chat.getEvents())
          .extracting(java.util.Map.Entry::getValue)
          .containsExactly("first text");

      tracer.getSpans().clear();
      final List<ToolCall> calls = List.of();
      assertThatThrownBy(
              () ->
                  ChatMetrics.run(
                      request(Protocol.OLLAMA, true),
                      e -> {},
                      sink -> {
                        sink.accept(new ChatEvent.ToolCalls(calls, null, null));
                        throw new IllegalStateException("down");
                      },
                      clock))
          .hasMessage("down");
      final io.micrometer.tracing.test.simple.SimpleSpan failed = tracer.onlySpan();
      assertThat(failed.getTags()).containsEntry("outcome", "error").doesNotContainKey("tokens.in");
      assertThat(failed.getError()).hasMessage("down");
      assertThat(failed.getEvents())
          .extracting(java.util.Map.Entry::getValue)
          .containsExactly("first tool call");
    } finally {
      Spans.use(null);
    }
  }

  @Test
  @DisplayName("the first text is kept; times are measured from a start that isn't zero")
  void firstTextFromANonZeroStart() {
    now.set(TimeUnit.MILLISECONDS.toNanos(1000));
    ChatMetrics.run(
        request(Protocol.OLLAMA, true),
        e -> {},
        sink -> {
          sink.text("");
          now.set(TimeUnit.MILLISECONDS.toNanos(1200));
          sink.text("Hi");
          now.set(TimeUnit.MILLISECONDS.toNanos(1500));
          sink.text(" there");
          now.set(TimeUnit.MILLISECONDS.toNanos(2000));
          sink.accept(new ChatEvent.Done(10, 5));
        },
        clock);
    assertThat(registry.find("router.chat.duration").timer().totalTime(TimeUnit.MILLISECONDS))
        .isEqualTo(1000);
    assertThat(registry.find("router.chat.ttft").timer().totalTime(TimeUnit.MILLISECONDS))
        .isEqualTo(200);
    assertThat(registry.find("router.chat.tokens.in").counter().count()).isEqualTo(5);
    // 10 tokens in the 0.8 s after the first text.
    assertThat(registry.find("router.chat.tokens.per.second").summary().mean()).isEqualTo(12.5);
  }

  @Test
  @DisplayName("a first text at the very start counts (TTFT 0); no input tokens, no counter")
  void firstTextAtTheStart() {
    ChatMetrics.run(
        request(Protocol.OLLAMA, true),
        e -> {},
        sink -> {
          sink.text("Hi");
          now.set(TimeUnit.MILLISECONDS.toNanos(100));
          sink.text(" there");
          now.set(TimeUnit.MILLISECONDS.toNanos(1000));
          sink.accept(new ChatEvent.Done(10, 0));
        },
        clock);
    final Timer ttft = registry.find("router.chat.ttft").timer();
    assertThat(ttft).isNotNull();
    assertThat(ttft.count()).isEqualTo(1);
    assertThat(ttft.totalTime(TimeUnit.MILLISECONDS)).isZero();
    assertThat(registry.find("router.chat.tokens.in").counter()).isNull();
    assertThat(registry.find("router.chat.tokens.per.second").summary().mean()).isEqualTo(10);
  }

  @Test
  @DisplayName("the first of several tool calls, even at the very start, is the first output")
  void firstToolCallAtTheStart() {
    ChatMetrics.run(
        request(Protocol.OPENAI, true),
        e -> {},
        sink -> {
          sink.accept(new ChatEvent.ToolCalls(List.<ToolCall>of(), 1, 2));
          now.set(TimeUnit.MILLISECONDS.toNanos(300));
          sink.accept(new ChatEvent.ToolCalls(List.<ToolCall>of(), 1, 2));
        },
        clock);
    final Timer ttft = registry.find("router.chat.ttft").timer();
    assertThat(ttft.count()).isEqualTo(1);
    assertThat(ttft.totalTime(TimeUnit.MILLISECONDS)).isZero();
  }

  @Test
  @DisplayName("outcomeOf looks 16 causes deep, no deeper")
  void causeDepth() {
    Throwable at15 = new ClientDisconnectedException(null);
    for (int i = 0; i < 15; i++) at15 = new RuntimeException(at15);
    final Throwable at16 = new RuntimeException(at15);
    assertThat(ChatMetrics.outcomeOf(at15)).isEqualTo("cancelled");
    assertThat(ChatMetrics.outcomeOf(at16)).isEqualTo("error");
  }
}
