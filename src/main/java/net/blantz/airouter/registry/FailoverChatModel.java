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
package net.blantz.airouter.registry;

import dev.langchain4j.model.ModelProvider;
import dev.langchain4j.model.chat.Capability;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.ChatRequestOptions;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.response.ChatResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * One role's chat model over every backend configured with that role (Ai-router#17): a call goes to
 * the first healthy backend, and one that can't be reached ({@link Connectivity}) is marked
 * unhealthy and the next is tried. Each member applies its own defaults (model, {@code num_ctx},
 * options) and listeners, so a second host really answers with its own model. A failure of the
 * request itself (a prompt over the window, a bad answer) is not retried elsewhere.
 *
 * <p>{@code ModelBeans} (in {@code wiring}) uses it only for a role with more than one backend;
 * with one, the role's bean is the plain model.
 */
public final class FailoverChatModel implements ChatModel {

  private static final Logger log = LoggerFactory.getLogger(FailoverChatModel.class);

  /**
   * One backend of the role and its model.
   *
   * @param backendId the backend's id in the registry
   * @param model the model built for that backend
   * @param <M> the model type
   */
  public record Member<M>(String backendId, M model) {}

  private final String role;
  private final List<Member<ChatModel>> members;
  private final BackendRegistry registry;

  /**
   * Creates the model.
   *
   * @param role the role, for log lines
   * @param members the role's backends in failover order (at least one)
   * @param registry backend health
   */
  public FailoverChatModel(
      final String role, final List<Member<ChatModel>> members, final BackendRegistry registry) {
    if (members.isEmpty()) throw new IllegalArgumentException("no backend for role " + role);
    this.role = role;
    this.members = List.copyOf(members);
    this.registry = registry;
  }

  /**
   * The members to try, in order: the healthy ones, or every one when none is marked healthy (a
   * mark can be stale; trying beats failing at once).
   *
   * @param registry backend health
   * @param members the role's members
   * @param <M> the model type
   * @return the members to try
   */
  static <M> List<Member<M>> order(final BackendRegistry registry, final List<Member<M>> members) {
    final List<Member<M>> healthy = new ArrayList<>();
    for (final Member<M> m : members) {
      if (registry.isHealthy(m.backendId())) healthy.add(m);
    }
    return healthy.isEmpty() ? members : healthy;
  }

  @Override
  public ChatResponse chat(final ChatRequest request) {
    return chat(request, null);
  }

  @Override
  public ChatResponse chat(final ChatRequest request, final @Nullable ChatRequestOptions options) {
    RuntimeException last = null;
    for (final Member<ChatModel> m : order(registry, members)) {
      try {
        return options == null ? m.model().chat(request) : m.model().chat(request, options);
      } catch (RuntimeException e) {
        if (!Connectivity.isFailure(e)) throw e;
        registry.markUnhealthy(m.backendId());
        log.warn(
            "Failover: role={} backend={} unreachable, trying the next — {}",
            role,
            m.backendId(),
            e.getMessage());
        last = e;
      }
    }
    throw last;
  }

  @Override
  public ChatResponse doChat(final ChatRequest request) {
    return chat(request, null);
  }

  @Override
  public ChatRequestParameters defaultRequestParameters() {
    return members.get(0).model().defaultRequestParameters();
  }

  @Override
  public ModelProvider provider() {
    return members.get(0).model().provider();
  }

  @Override
  public Set<Capability> supportedCapabilities() {
    return members.get(0).model().supportedCapabilities();
  }
}
