package com.lantz.airouter.feedback;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lantz.airouter.controller.FeedbackController;
import com.lantz.airouter.registry.BackendRegistry;
import dev.langchain4j.internal.CurrentInvocation;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.tracing.Span;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Plain unit tests pinning details of the request traces and the feedback votes. */
@DisplayName("feedback details")
class FeedbackMutationTest {

  @BeforeEach
  void reset() {
    RequestTrace.clear();
  }

  /** Runs on a new thread and waits for it; a failure there fails the test. */
  private static void onAnotherThread(final Runnable work) {
    final AtomicReference<Throwable> failure = new AtomicReference<>();
    final Thread t =
        Thread.ofPlatform()
            .start(
                () -> {
                  try {
                    work.run();
                  } catch (Throwable e) {
                    failure.set(e);
                  }
                });
    try {
      t.join();
    } catch (InterruptedException e) {
      throw new IllegalStateException(e);
    }
    if (failure.get() != null) throw new AssertionError(failure.get());
  }

  @Test
  @DisplayName("a vote counts per rating and the traced request's route")
  void countsVotes(@TempDir final Path dir) throws Exception {
    final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    Metrics.addRegistry(meters);
    try {
      RequestTrace.during("vote-1", "s", "OPENAI", "auto", () -> RequestTrace.route("rag"));
      new FeedbackController(mock(BackendRegistry.class), dir.resolve("f.jsonl").toString())
          .feedback(new ObjectMapper().readTree("{\"request_id\":\"vote-1\",\"rating\":\"up\"}"));
      assertEquals(
          1.0,
          meters
              .find("airouter.feedback")
              .tag("rating", "up")
              .tag("route", "rag")
              .counter()
              .count());
    } finally {
      Metrics.removeRegistry(meters);
    }
  }

  @Test
  @DisplayName("clear forgets every trace; a blank request id is not kept")
  void clearAndBlank() {
    RequestTrace.during("c1", "s", "OPENAI", "m", () -> {});
    RequestTrace.during(" ", "s", "OPENAI", "m", () -> {});
    assertTrue(RequestTrace.find("c1").isPresent());
    assertTrue(RequestTrace.find(" ").isEmpty());
    RequestTrace.clear();
    assertTrue(RequestTrace.find("c1").isEmpty());
  }

  @Test
  @DisplayName("the newest KEEP traces are kept")
  void keepsKeep() {
    for (int i = 0; i <= RequestTrace.KEEP; i++) {
      RequestTrace.during("k" + i, "s", "OPENAI", "m", () -> {});
    }
    assertTrue(RequestTrace.find("k0").isEmpty());
    assertTrue(RequestTrace.find("k1").isPresent());
  }

  @Test
  @DisplayName("chunks retrieved outside a request are ignored")
  void retrievedOutside() {
    onAnotherThread(() -> RequestTrace.retrieved(3));
  }

  @Test
  @DisplayName("a model is recorded for the request on the thread, not the invocation's")
  void modelPrefersTheThreadsRequest() {
    final UUID id = UUID.randomUUID();
    RequestTrace.during(
        "owner",
        "s",
        "OPENAI",
        "m",
        () -> {
          RequestTrace.invocation(id, null);
          onAnotherThread(
              () ->
                  RequestTrace.during(
                      "other", "s", "OPENAI", "m", () -> RequestTrace.model(id, "on-other")));
          onAnotherThread(() -> RequestTrace.model(id, "from-pool"));
        });
    assertEquals(List.of("on-other"), RequestTrace.find("other").orElseThrow().models());
    assertEquals(List.of("from-pool"), RequestTrace.find("owner").orElseThrow().models());
  }

  @Test
  @DisplayName("an invocation tied to one request is not taken over or ended by another")
  void invocationStaysWithItsRequest() {
    final UUID id = UUID.randomUUID();
    final Span span = Span.NOOP;
    final Object[] seen = new Object[1];
    RequestTrace.during(
        "first",
        "s",
        "OPENAI",
        "m",
        () -> {
          RequestTrace.invocation(id, span);
          onAnotherThread(
              () ->
                  RequestTrace.during(
                      "second", "s", "OPENAI", "m", () -> RequestTrace.invocation(id, null)));
          onAnotherThread(
              () -> {
                RequestTrace.model(id, "late");
                seen[0] = CurrentInvocation.callWithId(id, RequestTrace::invocationSpan);
              });
        });
    assertEquals(List.of("late"), RequestTrace.find("first").orElseThrow().models());
    assertEquals(span, seen[0]);
    // The request is over: its invocation has no span any more.
    onAnotherThread(
        () -> assertNull(CurrentInvocation.callWithId(id, RequestTrace::invocationSpan)));
  }

  @Test
  @DisplayName("carried work leaves the thread as it found it")
  void carryingRestores() {
    final Supplier<String>[] work = new Supplier[1];
    RequestTrace.during(
        "carrier",
        "s",
        "OPENAI",
        "m",
        () -> {
          RequestTrace.route("carried-route");
          work[0] = RequestTrace.carrying(() -> RequestTrace.seen().route());
        });
    onAnotherThread(
        () -> {
          assertEquals("carried-route", work[0].get());
          assertNull(RequestTrace.seen().route());
        });
    onAnotherThread(
        () ->
            RequestTrace.during(
                null,
                "s",
                "OPENAI",
                "m",
                () -> {
                  RequestTrace.route("own-route");
                  assertEquals("carried-route", work[0].get());
                  assertEquals("own-route", RequestTrace.seen().route());
                }));
  }
}
