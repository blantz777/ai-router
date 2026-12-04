package com.lantz.airouter.service;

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
