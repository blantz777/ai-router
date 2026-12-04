package com.lantz.airouter.feedback;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("RequestTrace")
class RequestTraceTest {

  @BeforeEach
  void reset() {
    RequestTrace.clear();
  }

  @Test
  @DisplayName("records route (first wins), models once, chunks summed and the tool")
  void records() {
    RequestTrace.route("ignored outside a request");
    RequestTrace.during(
        "r1",
        "s",
        "OPENAI",
        "auto",
        () -> {
          RequestTrace.route("rag");
          RequestTrace.route("fast");
          RequestTrace.model("qwen");
          RequestTrace.model("qwen");
          RequestTrace.model(null);
          RequestTrace.model("gpt-oss");
          RequestTrace.retrieved(3);
          RequestTrace.retrieved(2);
          RequestTrace.tool("web_search");
          // A nested request (a narration) is part of this one.
          RequestTrace.during("r2", "s", "OPENAI", "x", () -> RequestTrace.model("inner"));
        });
    final RequestTrace.Trace t = RequestTrace.find("r1").orElseThrow();
    assertEquals("rag", t.route());
    assertEquals(List.of("qwen", "gpt-oss", "inner"), t.models());
    assertEquals(5, t.retrievedChunks());
    assertEquals("web_search", t.tool());
    assertEquals("auto", t.requestedModel());
    assertTrue(RequestTrace.find("r2").isEmpty());
  }

  @Test
  @DisplayName("no request id: not traced; a failing request is still recorded; old ones go")
  void edges() {
    RequestTrace.during(null, "s", "OPENAI", "m", () -> RequestTrace.route("x"));
    RequestTrace.during(" ", "s", "OPENAI", "m", () -> RequestTrace.route("x"));
    assertThrows(
        IllegalStateException.class,
        () ->
            RequestTrace.during(
                "bad",
                "s",
                "OLLAMA",
                "m",
                () -> {
                  throw new IllegalStateException("x");
                }));
    assertTrue(RequestTrace.find("bad").isPresent());
    for (int i = 0; i <= RequestTrace.KEEP; i++) {
      RequestTrace.during("id" + i, "s", "OPENAI", "m", () -> {});
    }
    assertTrue(RequestTrace.find("id0").isEmpty());
    assertTrue(RequestTrace.find("id" + RequestTrace.KEEP).isPresent());
  }

  @Test
  @DisplayName("seen: route, first model and first node while a request runs, with or without id")
  void seen() {
    assertEquals(new RequestTrace.Seen(null, null, null), RequestTrace.seen());
    RequestTrace.node("ignored outside a request");
    final RequestTrace.Seen[] inside = new RequestTrace.Seen[2];
    RequestTrace.during(
        null,
        "s",
        "OLLAMA",
        "fast",
        () -> {
          inside[0] = RequestTrace.seen();
          RequestTrace.route("fast-stream");
          RequestTrace.model("qwen3.5:4b");
          RequestTrace.model("gpt-oss:120b");
          RequestTrace.node("ultra128");
          RequestTrace.node("ultra64");
          inside[1] = RequestTrace.seen();
        });
    assertEquals(new RequestTrace.Seen(null, null, null), inside[0]);
    assertEquals(new RequestTrace.Seen("fast-stream", "qwen3.5:4b", "ultra128"), inside[1]);
    assertEquals(new RequestTrace.Seen(null, null, null), RequestTrace.seen());
  }

  @Test
  @DisplayName("an invocation tied to a request records its model from any thread, until it ends")
  void invocations() throws InterruptedException {
    final java.util.UUID id = java.util.UUID.randomUUID();
    final java.util.UUID other = java.util.UUID.randomUUID();
    RequestTrace.invocation(id, null); // outside a request: nothing
    RequestTrace.model(id, "ignored");
    final RequestTrace.Seen[] inside = new RequestTrace.Seen[1];
    RequestTrace.during(
        "inv",
        "s",
        "OPENAI",
        "plan",
        () -> {
          RequestTrace.invocation(null, null);
          RequestTrace.invocation(id, null);
          RequestTrace.invocation(id, null); // twice: still one
          final Thread t =
              Thread.ofPlatform()
                  .start(
                      () -> {
                        RequestTrace.model(id, "qwen3.6:35b-mlx");
                        RequestTrace.model(id, null);
                        RequestTrace.model(other, "unknown invocation");
                        RequestTrace.model(null, "no invocation");
                      });
          try {
            t.join();
          } catch (InterruptedException e) {
            throw new IllegalStateException(e);
          }
          RequestTrace.model(null, "qwen3.6:35b-mlx"); // on the request's thread: same model
          inside[0] = RequestTrace.seen();
        });
    assertEquals("qwen3.6:35b-mlx", inside[0].model());
    assertEquals(
        java.util.List.of("qwen3.6:35b-mlx"), RequestTrace.find("inv").orElseThrow().models());
    // The request is over: its invocation is forgotten.
    RequestTrace.during(
        "after",
        "s",
        "OPENAI",
        "plan",
        () -> {
          final Thread t = Thread.ofPlatform().start(() -> RequestTrace.model(id, "late"));
          try {
            t.join();
          } catch (InterruptedException e) {
            throw new IllegalStateException(e);
          }
        });
    assertEquals(java.util.List.of(), RequestTrace.find("after").orElseThrow().models());
  }

  @Test
  @DisplayName("carrying: work on another thread is traced as part of the request")
  void carrying() throws InterruptedException {
    final java.util.function.Supplier<String> none = () -> "x";
    org.junit.jupiter.api.Assertions.assertSame(none, RequestTrace.carrying(none));
    RequestTrace.during(
        "carried",
        "s",
        "OPENAI",
        "review",
        () -> {
          final java.util.function.Supplier<String> work =
              RequestTrace.carrying(
                  () -> {
                    RequestTrace.model("critic-2");
                    RequestTrace.node("ultra64");
                    return "ok";
                  });
          final Thread t =
              Thread.ofPlatform()
                  .start(
                      () -> {
                        final String unused = work.get(); // only its side effect matters here
                      });
          try {
            t.join();
          } catch (InterruptedException e) {
            throw new IllegalStateException(e);
          }
          // On a thread already in another request: that request comes back afterwards.
          RequestTrace.during(
              null,
              "s2",
              "OPENAI",
              "fast",
              () -> {
                final Thread inner =
                    Thread.ofPlatform()
                        .start(
                            () ->
                                RequestTrace.during(
                                    null,
                                    "s3",
                                    "OPENAI",
                                    "fast",
                                    () -> {
                                      final String unused = work.get();
                                      RequestTrace.route("own");
                                      assertEquals("own", RequestTrace.seen().route());
                                    }));
                try {
                  inner.join();
                } catch (InterruptedException e) {
                  throw new IllegalStateException(e);
                }
              });
        });
    final RequestTrace.Trace t = RequestTrace.find("carried").orElseThrow();
    assertEquals(java.util.List.of("critic-2"), t.models());
  }

  @Test
  @DisplayName(
      "a thread inside a request's invocation records into that request and finds its span")
  void currentInvocation() throws InterruptedException {
    final java.util.UUID id = java.util.UUID.randomUUID();
    final io.micrometer.tracing.Span span = io.micrometer.tracing.Span.NOOP;
    final Object[] seenSpan = new Object[3];
    org.junit.jupiter.api.Assertions.assertNull(RequestTrace.invocationSpan());
    RequestTrace.during(
        "current-inv",
        "s",
        "OPENAI",
        "brainiac",
        () -> {
          RequestTrace.invocation(id, span);
          seenSpan[0] = RequestTrace.invocationSpan(); // the request's own thread: none
          final Thread t =
              Thread.ofPlatform()
                  .start(
                      () -> {
                        seenSpan[1] = RequestTrace.invocationSpan(); // no invocation: none
                        dev.langchain4j.internal.CurrentInvocation.callWithId(
                            id,
                            () -> {
                              seenSpan[2] = RequestTrace.invocationSpan();
                              RequestTrace.route("brainiac");
                              RequestTrace.model("gpt-oss:120b");
                              RequestTrace.node("ultra128");
                              RequestTrace.tool("web_search");
                              RequestTrace.retrieved(2);
                              return null;
                            });
                        dev.langchain4j.internal.CurrentInvocation.callWithId(
                            java.util.UUID.randomUUID(),
                            () -> {
                              RequestTrace.tool("unknown invocation");
                              return null;
                            });
                      });
          try {
            t.join();
          } catch (InterruptedException e) {
            throw new IllegalStateException(e);
          }
        });
    org.junit.jupiter.api.Assertions.assertNull(seenSpan[0]);
    org.junit.jupiter.api.Assertions.assertNull(seenSpan[1]);
    org.junit.jupiter.api.Assertions.assertSame(span, seenSpan[2]);
    final RequestTrace.Trace t = RequestTrace.find("current-inv").orElseThrow();
    assertEquals("brainiac", t.route());
    assertEquals(java.util.List.of("gpt-oss:120b"), t.models());
    assertEquals("web_search", t.tool());
    assertEquals(2, t.retrievedChunks());
  }
}
