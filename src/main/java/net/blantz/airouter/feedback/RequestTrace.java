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
package net.blantz.airouter.feedback;

import dev.langchain4j.internal.CurrentInvocation;
import io.micrometer.tracing.Span;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.jspecify.annotations.Nullable;

/**
 * What one chat request did, for feedback on its answer (spock#12): its route, the models that
 * answered, how many retrieved chunks went in and which tool ran. Recorded on the request's thread
 * while {@link #during} runs ({@code ClusterService.chat}), by the places that decide or see it
 * (the category router, the agents' model listener, the retriever, the keyword tools, the node
 * gates), and kept for the newest {@link #KEEP} requests that carried a client request id. Every
 * request is traced while it runs, id or not, so its chat metrics ({@code
 * net.blantz.airouter.service.ChatMetrics}) can read what it did ({@link #seen()}).
 *
 * <p>An agent's model call may end on another thread: a streamed answer finishes on the HTTP
 * client's, and a stream that fails over starts its next attempt there (Ai-router#32). So the
 * agents' model listener registers each call's LangChain4j invocation id while it is still on the
 * request's thread ({@link #invocation}), and the call's answer finds the request by that id
 * ({@link #model(UUID, String)}) wherever it arrives. A streamed answer's tool calls, and the model
 * call after them, also run on the HTTP client's thread; LangChain4j keeps the invocation id in a
 * thread-local there ({@code CurrentInvocation}, internal API), so a thread with no request of its
 * own records into the request its invocation is tied to, and {@link #invocationSpan} gives {@code
 * Spans} the span to open its spans under. The ids are forgotten when the request ends.
 */
public final class RequestTrace {

  /** Requests kept, newest first out. */
  static final int KEEP = 2000;

  /**
   * One request.
   *
   * @param requestId the client's id ({@code metadata.request_id})
   * @param session the session
   * @param protocol the wire format
   * @param requestedModel the model the client named
   * @param route the route taken ({@code fast-stream}, {@code rag}, {@code brainiac}, …)
   * @param models the models that answered, in order
   * @param retrievedChunks document chunks given to the model ({@code 0}: no RAG)
   * @param tool the keyword or MCP tool that ran, or {@code null}
   * @param startedAt when it started
   * @param millis how long it took
   */
  public record Trace(
      String requestId,
      String session,
      String protocol,
      @Nullable String requestedModel,
      @Nullable String route,
      List<String> models,
      int retrievedChunks,
      @Nullable String tool,
      Instant startedAt,
      long millis) {}

  /**
   * What the request running on this thread has done so far.
   *
   * @param route the route, or {@code null}
   * @param model the first model that answered, or {@code null}
   * @param node the first node it ran on, or {@code null}
   */
  public record Seen(@Nullable String route, @Nullable String model, @Nullable String node) {}

  /** What a request has done so far. */
  private static final class InFlight {
    private @Nullable String route;
    // Guarded by itself: a model call's answer may add to it from another thread.
    private final List<String> models = new ArrayList<>();
    private int retrieved;
    private @Nullable String tool;
    private @Nullable String node;
    private final Set<UUID> invocations = ConcurrentHashMap.newKeySet();

    void addModel(final String model) {
      synchronized (models) {
        if (!models.contains(model)) models.add(model);
      }
    }

    List<String> models() {
      synchronized (models) {
        return List.copyOf(models);
      }
    }
  }

  private static final ThreadLocal<InFlight> CURRENT = new ThreadLocal<>();
  private static final Map<UUID, Bound> BY_INVOCATION = new ConcurrentHashMap<>();

  /** An invocation's request, and the span that was current when it started (or null). */
  private record Bound(InFlight trace, @Nullable Span span) {}

  private static final Map<String, Trace> BY_ID =
      new LinkedHashMap<>(256, 0.75f, false) {
        @Override
        protected boolean removeEldestEntry(final Map.Entry<String, Trace> eldest) {
          return size() > KEEP;
        }
      };

  private RequestTrace() {}

  /**
   * Runs a request while tracing it; only a request with an id is kept afterwards.
   *
   * @param requestId the client's id, or {@code null}
   * @param session the session
   * @param protocol the wire format
   * @param requestedModel the model the client named
   * @param call the request
   */
  public static void during(
      final @Nullable String requestId,
      final String session,
      final String protocol,
      final @Nullable String requestedModel,
      final Runnable call) {
    if (CURRENT.get() != null) {
      call.run();
      return;
    }
    final InFlight open = new InFlight();
    final Instant start = Instant.now();
    CURRENT.set(open);
    try {
      call.run();
    } finally {
      CURRENT.remove();
      open.invocations.forEach(BY_INVOCATION::remove);
      if (requestId != null && !requestId.isBlank())
        keep(requestId, session, protocol, requestedModel, open, start);
    }
  }

  private static void keep(
      final String requestId,
      final String session,
      final String protocol,
      final @Nullable String requestedModel,
      final InFlight open,
      final Instant start) {
    final Trace t =
        new Trace(
            requestId,
            session,
            protocol,
            requestedModel,
            open.route,
            open.models(),
            open.retrieved,
            open.tool,
            start,
            java.time.Duration.between(start, Instant.now()).toMillis());
    synchronized (BY_ID) {
      BY_ID.put(requestId, t);
    }
  }

  /**
   * Records the route (the first one set wins: the outermost decision).
   *
   * @param route the route
   */
  public static void route(final @Nullable String route) {
    final InFlight o = active();
    if (o == null) return;
    synchronized (o) {
      if (o.route == null) o.route = route;
    }
  }

  /** The request on this thread, else the one this thread's LangChain4j invocation is tied to. */
  private static @Nullable InFlight active() {
    final InFlight o = CURRENT.get();
    if (o != null) return o;
    final Bound b = bound(CurrentInvocation.invocationId());
    return b == null ? null : b.trace();
  }

  private static @Nullable Bound bound(final UUID invocation) {
    return invocation == null ? null : BY_INVOCATION.get(invocation);
  }

  /**
   * Records a model that answered.
   *
   * @param model its name
   */
  public static void model(final @Nullable String model) {
    final InFlight o = active();
    if (o != null && model != null) o.addModel(model);
  }

  /**
   * Ties a LangChain4j invocation (an agent call) to the request running on this thread, so its
   * model calls can be recorded from any thread ({@link #model(UUID, String)}). Outside a request,
   * or without an id, nothing happens.
   *
   * @param invocation the invocation id, or {@code null}
   * @param span the span current on this thread, or {@code null}
   */
  public static void invocation(final @Nullable UUID invocation, final @Nullable Span span) {
    final InFlight o = CURRENT.get();
    if (o != null
        && invocation != null
        && BY_INVOCATION.putIfAbsent(invocation, new Bound(o, span)) == null) {
      o.invocations.add(invocation);
    }
  }

  /**
   * The span to open spans under on a thread that runs part of a LangChain4j invocation for a
   * request elsewhere (a streamed answer's tool call, the model call after it).
   *
   * @return that span; {@code null} on a request's own thread or outside any invocation
   */
  public static @Nullable Span invocationSpan() {
    if (CURRENT.get() != null) return null;
    final Bound b = bound(CurrentInvocation.invocationId());
    return b == null ? null : b.span();
  }

  /**
   * Records a model that answered an agent call: for the request on this thread, else for the
   * request the call's invocation was tied to ({@link #invocation}).
   *
   * @param invocation the call's invocation id, or {@code null}
   * @param model its name
   */
  public static void model(final UUID invocation, final String model) {
    InFlight o = active();
    if (o == null) {
      final Bound b = bound(invocation);
      if (b != null) o = b.trace();
    }
    if (o != null && model != null) o.addModel(model);
  }

  /**
   * Records the node a call ran on (the first one set wins).
   *
   * @param node the node id
   */
  public static void node(final String node) {
    final InFlight o = active();
    if (o == null) return;
    synchronized (o) {
      if (o.node == null) o.node = node;
    }
  }

  /**
   * Work the request on this thread hands to another thread (the review route's second critic),
   * traced as part of that request while it runs there.
   *
   * @param work the work
   * @param <T> its result
   * @return the work, carrying this thread's request; {@code work} itself outside a request
   */
  public static <T> java.util.function.Supplier<T> carrying(
      final java.util.function.Supplier<T> work) {
    final InFlight o = CURRENT.get();
    if (o == null) return work;
    return () -> {
      final InFlight before = CURRENT.get();
      CURRENT.set(o);
      try {
        return work.get();
      } finally {
        if (before == null) CURRENT.remove();
        else CURRENT.set(before);
      }
    };
  }

  /**
   * What the request running on this thread has done so far.
   *
   * @return its route, first model and node, all {@code null} outside a request
   */
  public static Seen seen() {
    final InFlight o = CURRENT.get();
    if (o == null) return new Seen(null, null, null);
    final List<String> models = o.models();
    synchronized (o) {
      return new Seen(o.route, models.isEmpty() ? null : models.get(0), o.node);
    }
  }

  /**
   * Records retrieved chunks given to a model.
   *
   * @param chunks how many
   */
  public static void retrieved(final int chunks) {
    final InFlight o = active();
    if (o == null) return;
    synchronized (o) {
      o.retrieved += chunks;
    }
  }

  /**
   * Records the tool that ran.
   *
   * @param tool its name
   */
  public static void tool(final String tool) {
    final InFlight o = active();
    if (o == null) return;
    synchronized (o) {
      o.tool = tool;
    }
  }

  /**
   * A traced request.
   *
   * @param requestId the client's id
   * @return its trace, empty when unknown (never traced, or too old)
   */
  public static Optional<Trace> find(final String requestId) {
    synchronized (BY_ID) {
      return Optional.ofNullable(BY_ID.get(requestId));
    }
  }

  /** Forgets every trace (tests). */
  public static void clear() {
    synchronized (BY_ID) {
      BY_ID.clear();
    }
  }
}
