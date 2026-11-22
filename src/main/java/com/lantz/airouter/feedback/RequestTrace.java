package com.lantz.airouter.feedback;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What one chat request did, for feedback on its answer (spock#12): its route, the models that
 * answered, how many retrieved chunks went in and which tool ran. Recorded on the request's thread
 * while {@link #during} runs ({@code ClusterService.chat}), by the places that decide or see it
 * (the category router, the agents' model listener, the retriever, the keyword tools), and kept for
 * the newest {@link #KEEP} requests that carried a client request id.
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
      String requestedModel,
      String route,
      List<String> models,
      int retrievedChunks,
      String tool,
      Instant startedAt,
      long millis) {}

  /** What a request has done so far. */
  private static final class InFlight {
    private String route;
    private final List<String> models = new ArrayList<>();
    private int retrieved;
    private String tool;
  }

  private static final ThreadLocal<InFlight> CURRENT = new ThreadLocal<>();
  private static final Map<String, Trace> BY_ID =
      new LinkedHashMap<>(256, 0.75f, false) {
        @Override
        protected boolean removeEldestEntry(final Map.Entry<String, Trace> eldest) {
          return size() > KEEP;
        }
      };

  private RequestTrace() {}

  /**
   * Runs a request while tracing it; with no request id it runs untraced.
   *
   * @param requestId the client's id, or {@code null}
   * @param session the session
   * @param protocol the wire format
   * @param requestedModel the model the client named
   * @param call the request
   */
  public static void during(
      final String requestId,
      final String session,
      final String protocol,
      final String requestedModel,
      final Runnable call) {
    if (requestId == null || requestId.isBlank() || CURRENT.get() != null) {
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
      final Trace t =
          new Trace(
              requestId,
              session,
              protocol,
              requestedModel,
              open.route,
              List.copyOf(open.models),
              open.retrieved,
              open.tool,
              start,
              java.time.Duration.between(start, Instant.now()).toMillis());
      synchronized (BY_ID) {
        BY_ID.put(requestId, t);
      }
    }
  }

  /**
   * Records the route (the first one set wins: the outermost decision).
   *
   * @param route the route
   */
  public static void route(final String route) {
    final InFlight o = CURRENT.get();
    if (o != null && o.route == null) o.route = route;
  }

  /**
   * Records a model that answered.
   *
   * @param model its name
   */
  public static void model(final String model) {
    final InFlight o = CURRENT.get();
    if (o != null && model != null && !o.models.contains(model)) o.models.add(model);
  }

  /**
   * Records retrieved chunks given to a model.
   *
   * @param chunks how many
   */
  public static void retrieved(final int chunks) {
    final InFlight o = CURRENT.get();
    if (o != null) o.retrieved += chunks;
  }

  /**
   * Records the tool that ran.
   *
   * @param tool its name
   */
  public static void tool(final String tool) {
    final InFlight o = CURRENT.get();
    if (o != null) o.tool = tool;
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
  static void clear() {
    synchronized (BY_ID) {
      BY_ID.clear();
    }
  }
}
