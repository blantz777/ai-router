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

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Optional;
import net.blantz.airouter.provider.ProxyService;
import net.blantz.airouter.registry.BackendRegistry;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;

/**
 * {@code vision}: a raw multimodal passthrough to the vision backend. The text-only category route
 * cannot carry images, so it refuses.
 */
@Component
public class VisionRouteHandler implements RouteHandler, PassthroughRoute {

  private final BackendRegistry backendRegistry;
  private final ProxyService proxyService;

  /**
   * Creates the handler.
   *
   * @param backendRegistry finds the vision backend
   * @param proxyService forwards the request body
   */
  public VisionRouteHandler(
      final BackendRegistry backendRegistry, final ProxyService proxyService) {
    this.backendRegistry = backendRegistry;
    this.proxyService = proxyService;
  }

  @Override
  public Role role() {
    return Role.VISION;
  }

  @Override
  public String label() {
    return "Vision (raw passthrough)";
  }

  /**
   * Always throws: images reach the vision backend only through {@link #passthrough}.
   *
   * @throws UnsupportedOperationException always
   */
  @Override
  public String answer(final RouteDecision decision, final String sid, final String prompt) {
    throw new UnsupportedOperationException(
        "The 'vision' model requires an image_url content block — call POST "
            + "/v1/chat/completions with a multimodal message body, not a plain-text"
            + " prompt.");
  }

  /**
   * Handles {@code model="vision"} (or its alias) as a raw multimodal passthrough: the full request
   * body — including {@code image_url} content blocks — is forwarded verbatim to the configured
   * vision backend's native OpenAI-compatible endpoint, bypassing the text-only dispatch pipeline
   * entirely. See {@link Role#VISION}.
   *
   * @param requestBody the full, unmodified OpenAI-format request body
   * @param modelHint optional model or alias from the request (may be {@code null})
   * @return the vision backend's raw response, or empty if {@code modelHint} doesn't resolve to the
   *     vision role or no healthy vision backend is configured
   */
  @Override
  public Optional<JsonNode> passthrough(
      final JsonNode requestBody, final @Nullable String modelHint) {
    if (RouteResolver.aliasRole(modelHint) != Role.VISION) return Optional.empty();
    return backendRegistry
        .findByRole(Role.VISION.key())
        .map(backend -> proxyService.forwardRawOpenAi(requestBody, backend));
  }
}
