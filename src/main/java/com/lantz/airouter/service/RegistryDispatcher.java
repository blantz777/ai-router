package com.lantz.airouter.service;

import com.lantz.airouter.provider.ProxyService;
import com.lantz.airouter.registry.BackendEntry;
import com.lantz.airouter.registry.BackendRegistry;
import com.lantz.airouter.registry.BackendType;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Routes a model the {@link BackendRegistry} knows: to the backend's agent (through the category
 * route, keyword-tool step included, run at most once across failover attempts) when the model is
 * the one that agent is wired to, otherwise forwarded via {@link ProxyService} without keyword
 * tools. Failover iterates the ordered candidate list; only a backend that can't be reached is
 * marked unhealthy. A model that can't chat (an image model), or no backend at all, falls back to
 * the default route.
 */
@Component
public class RegistryDispatcher {

  private static final Logger log = LoggerFactory.getLogger(RegistryDispatcher.class);

  private final BackendRegistry backendRegistry;
  private final ProxyService proxyService;
  private final CategoryRouter router;

  /**
   * Creates the dispatcher.
   *
   * @param backendRegistry backend health and model index
   * @param proxyService forward-proxy for non-agent models
   * @param router the category and default routes
   */
  public RegistryDispatcher(
      final BackendRegistry backendRegistry,
      final ProxyService proxyService,
      final CategoryRouter router) {
    this.backendRegistry = backendRegistry;
    this.proxyService = proxyService;
    this.router = router;
  }

  /**
   * Dispatches to the first backend serving the decision's model hint that answers, falling back to
   * the default route.
   *
   * @param decision the request's route decision (its {@link RouteDecision#modelHint} names the
   *     model)
   * @param sid the session id
   * @return the answer
   */
  public String dispatch(final RouteDecision decision, final String sid) {
    final String modelHint = decision.modelHint();
    final String prompt = decision.prompt();
    final List<BackendEntry> candidates = backendRegistry.resolve(modelHint);
    String imageOnlyNote = null;
    RouteDecision current = decision;
    for (final BackendEntry backend : candidates) {
      try {
        log.info(
            "Dispatch: model='{}' → backend='{}' (role={}) session={}",
            modelHint,
            backend.id(),
            backend.role(),
            sid);
        if (isAgentBacked(backend, modelHint)) {
          // The category route runs the keyword-tool step; a failover attempt must not repeat it.
          final RouteDecision attempt = current;
          current = current.afterToolStep();
          return router.route(attempt, backend.role(), sid, prompt);
        }
        // Proxied to the backend's own model: keyword tools are deliberately skipped.
        return proxyService.forward(prompt, backend, modelHint, sid);
      } catch (Exception e) {
        if (isImageOnlyError(e)) {
          // The model exists but doesn't support chat (e.g. x/flux2-klein:4b).
          // This is a user error, not a backend failure — don't mark unhealthy
          // and don't bother trying other backends that will return the same 400.
          log.warn(
              "Dispatch: model='{}' does not support chat — falling back to FastAgent with note",
              modelHint);
          imageOnlyNote = imageOnlyNote(modelHint);
          break;
        }
        final boolean unreachable = isConnectivityFailure(e);
        log.warn(
            "Dispatch: backend='{}' failed for model='{}'{}, trying next: {}",
            backend.id(),
            modelHint,
            unreachable ? " (unreachable, marked unhealthy)" : "",
            e.getMessage());
        // Only a backend that can't be reached is unhealthy. A failure caused by the request (a
        // prompt over the context window, a tool error, a bad answer) would otherwise take a
        // working backend out of routing for every user until the next health probe.
        if (unreachable) backendRegistry.markUnhealthy(backend.id());
      }
    }
    String downgradeNote = null;
    if (imageOnlyNote == null && !candidates.isEmpty()) {
      log.warn(
          "Dispatch: all backends for model='{}' failed — falling back to FastAgent", modelHint);
      downgradeNote = downgradeNote(modelHint);
    } else if (imageOnlyNote == null) {
      log.debug(
          "Dispatch: model='{}' not in registry — routing to FastAgent session={}", modelHint, sid);
    }
    final String response = router.fastOrStrong(current, sid, prompt);
    if (imageOnlyNote != null) return response + imageOnlyNote;
    return downgradeNote != null ? response + downgradeNote : response;
  }

  /**
   * The note on an answer whose model failed on every backend, so the user knows a smaller model
   * answered (Ai-router#17).
   *
   * @param modelHint the model asked for
   * @return the note
   */
  static String downgradeNote(final String modelHint) {
    return "\n\n---\n_Note: `"
        + modelHint
        + "` didn't answer (every backend for it failed), so the router's fast model answered"
        + " instead._";
  }

  /**
   * Whether a backend answers this model through its LangChain4j agent (and so the full category
   * route, keyword tools included) rather than a plain forward via {@link ProxyService}.
   *
   * <p>The agent is used only for an Ollama backend's primary model (the model the agent is wired
   * to). Any other model on that backend — e.g. an image model on the same machine — and every
   * cloud backend is forwarded directly, so it is not routed through an unrelated specialist agent.
   * A forwarded model never runs keyword MCP tools: the client asked for that real model by name.
   */
  private static boolean isAgentBacked(final BackendEntry backend, final String modelHint) {
    return backend.type() == BackendType.OLLAMA
        && modelHint != null
        && modelHint.equals(backend.defaultModel());
  }

  /** The note appended to the fallback answer when the requested model only generates images. */
  static String imageOnlyNote(final String modelHint) {
    return "\n\n---\n_Note: `"
        + modelHint
        + "` is an image-generation model"
        + " and does not support chat. Please select a text model for conversation._";
  }

  /** Whether a dispatch failure says the model doesn't support chat (an image-only model). */
  static boolean isImageOnlyError(final Exception e) {
    final String msg = e.getMessage();
    return msg != null && msg.contains("does not support chat");
  }

  /**
   * Whether a dispatch failure means the backend itself could not be reached (connection refused or
   * reset, unknown host, connect/read timeout), as opposed to a failure of this one request.
   *
   * @param e the failure (may be {@code null})
   * @return {@code true} for a connectivity failure anywhere in the cause chain
   */
  static boolean isConnectivityFailure(final Throwable e) {
    for (Throwable t = e; t != null; t = t.getCause()) {
      if (t instanceof java.net.ConnectException
          || t instanceof java.net.NoRouteToHostException
          || t instanceof java.net.UnknownHostException
          || t instanceof java.net.SocketTimeoutException
          || t instanceof java.net.http.HttpTimeoutException
          || t instanceof java.nio.channels.ClosedChannelException
          || t instanceof dev.langchain4j.exception.TimeoutException) return true;
    }
    return false;
  }
}
