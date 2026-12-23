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

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import net.blantz.airouter.provider.ProxyService;
import net.blantz.airouter.registry.BackendEntry;
import net.blantz.airouter.registry.BackendRegistry;
import net.blantz.airouter.registry.BackendType;
import org.jspecify.annotations.Nullable;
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
    final @Nullable String modelHint = decision.modelHint();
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

  /** Streams a proxied Ollama model; without it (tests) such a model arrives in one piece. */
  private FastStreamService fastStream;

  /**
   * Lets a proxied Ollama model stream (Ai-router#20).
   *
   * @param fastStream the streaming client
   */
  @org.springframework.beans.factory.annotation.Autowired(required = false)
  public void setFastStream(final FastStreamService fastStream) {
    this.fastStream = fastStream;
  }

  /**
   * Streams the answer of a model the registry knows (Ai-router#20; it used to arrive in one
   * piece): an agent-backed model through its category's stream (keyword tools included), a model
   * proxied to an Ollama node straight from that node with the client's history, a cloud model in
   * one piece. Failover is as in {@link #dispatch}, but only until the first piece reached the
   * client; after that a failure is the answer's.
   *
   * @param decision the request's route decision
   * @param sid the session id
   * @param history the client's earlier turns
   * @param images images attached to the prompt
   * @param onText receives each piece of the answer
   */
  public void stream(
      final RouteDecision decision,
      final String sid,
      final List<net.blantz.protocol.backend.ChatTurn> history,
      final List<String> images,
      final Consumer<String> onText) {
    final @Nullable String modelHint = decision.modelHint();
    final String prompt = decision.prompt();
    final List<BackendEntry> candidates = backendRegistry.resolve(modelHint);
    String note = null;
    RouteDecision current = decision;
    for (final BackendEntry backend : candidates) {
      final AtomicBoolean sent = new AtomicBoolean();
      final Consumer<String> counted =
          text -> {
            sent.set(true);
            onText.accept(text);
          };
      try {
        log.info(
            "Dispatch: model='{}' → backend='{}' (role={}, streaming) session={}",
            modelHint,
            backend.id(),
            backend.role(),
            sid);
        if (isAgentBacked(backend, modelHint)) {
          final RouteDecision attempt = current;
          current = current.afterToolStep();
          router.stream(attempt, backend.role(), sid, prompt, counted);
        } else if (backend.type() == BackendType.OLLAMA && fastStream != null) {
          fastStream.streamFrom(
              new FastStreamService.Target(
                  backend.url(),
                  modelHint,
                  // Not the backend's default model (that one is agent-backed, above), so the
                  // backend's num-ctx doesn't apply: Ollama's own default is used.
                  null,
                  backend.timeout(),
                  null),
              sid,
              history,
              prompt,
              images,
              counted);
        } else {
          counted.accept(proxyService.forward(prompt, backend, modelHint, sid));
        }
        return;
      } catch (RuntimeException e) {
        if (sent.get()) throw e;
        if (isImageOnlyError(e)) {
          note = imageOnlyNote(modelHint);
          break;
        }
        final boolean unreachable = isConnectivityFailure(e);
        log.warn(
            "Dispatch: backend='{}' failed for model='{}'{}, trying next: {}",
            backend.id(),
            modelHint,
            unreachable ? " (unreachable, marked unhealthy)" : "",
            e.getMessage());
        if (unreachable) backendRegistry.markUnhealthy(backend.id());
      }
    }
    if (note == null && !candidates.isEmpty()) note = downgradeNote(modelHint);
    final String response = router.fastOrStrong(current, sid, prompt);
    onText.accept(note == null ? response : response + note);
  }

  /**
   * The note on an answer whose model failed on every backend, so the user knows a smaller model
   * answered (Ai-router#17).
   *
   * @param modelHint the model asked for
   * @return the note
   */
  static String downgradeNote(final @Nullable String modelHint) {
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
  private static boolean isAgentBacked(
      final BackendEntry backend, final @Nullable String modelHint) {
    return backend.type() == BackendType.OLLAMA
        && modelHint != null
        && modelHint.equals(backend.defaultModel());
  }

  /** The note appended to the fallback answer when the requested model only generates images. */
  static String imageOnlyNote(final @Nullable String modelHint) {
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
    return net.blantz.airouter.registry.Connectivity.isFailure(e);
  }
}
