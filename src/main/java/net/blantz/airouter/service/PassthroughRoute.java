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
import org.jspecify.annotations.Nullable;

/**
 * A route that takes a whole OpenAI-format request body rather than a text prompt: images, system
 * messages and {@code response_format} reach the backend as the client sent them. {@link
 * ClusterService#passthrough} asks each in turn.
 */
public interface PassthroughRoute {

  /**
   * Answers the request if its model names this route.
   *
   * @param requestBody the full, unmodified OpenAI-format request body
   * @param modelHint the model or alias the request names (may be {@code null})
   * @return the backend's raw response, or empty if the model isn't this route's (or the route has
   *     no backend)
   */
  Optional<JsonNode> passthrough(JsonNode requestBody, @Nullable String modelHint);
}
