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
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import net.blantz.airouter.provider.ProxyService;
import net.blantz.airouter.registry.BackendEntry;
import net.blantz.airouter.registry.BackendRegistry;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * {@code apple} and {@code apple-advanced}: Apple's on-device Foundation Model, served by {@code fm
 * serve} on each Mac that runs it (backends with {@code role=apple}). For short jobs that would
 * otherwise take an Ollama slot: conversation titles and summaries, recipe tags, OCR.
 *
 * <p>The whole request body is forwarded (system message, {@code response_format}, images), to the
 * first healthy backend whose context window fits it: the prompt's text at about 3.2 bytes a token
 * ({@code fm count-tokens} on our documents), plus room for the reply. So a short job runs on
 * defiant (AFM 3 Core, 4K) and a longer one on shuttle (AFM 3 Core Advanced, 8K). {@code
 * apple-advanced} asks for the larger model: backends by context size, largest first. A backend
 * that fails is marked unhealthy and the next one tried, but never the role's last healthy one on a
 * single error. A prompt the model's safety guardrails refuse (HTTP 500 from {@code fm serve}) is
 * an answer about the prompt, not a sick backend: it is returned as a refusal ({@code
 * finish_reason: content_filter}), nothing is marked and no other backend is tried, since every one
 * runs the same model (Ai-router#26: one refused RSS summary took the route down for a minute, 126
 * failed calls). Only the on-device model {@code system} is ever named; the off-device {@code pcc}
 * is not discovered either ({@code backends[*].models}).
 */
@Component
public class AppleRouteHandler implements RouteHandler, PassthroughRoute {

  /** The alias for the first backend a request fits. */
  public static final String ALIAS = "apple";

  /** The alias that prefers the backend with the larger model and context. */
  public static final String ADVANCED_ALIAS = "apple-advanced";

  /** The on-device model {@code fm serve} names. */
  static final String MODEL = "system";

  /** Room left for the reply when a request sets no {@code max_tokens}. */
  static final int REPLY_RESERVE_TOKENS = 512;

  /** What a text-only protocol gets when the guardrails refuse its prompt. */
  static final String REFUSAL_NOTE =
      "The Apple on-device model declined to answer this prompt (its safety guardrails).";

  /** Bytes of English text per token, measured with {@code fm count-tokens}. */
  static final double BYTES_PER_TOKEN = 3.2;

  private static final Logger log = LoggerFactory.getLogger(AppleRouteHandler.class);
  private static final ObjectMapper MAPPER = new ObjectMapper();

  private final BackendRegistry backendRegistry;
  private final ProxyService proxyService;

  /**
   * Creates the handler.
   *
   * @param backendRegistry finds the Apple backends and their health
   * @param proxyService forwards the request body
   */
  public AppleRouteHandler(final BackendRegistry backendRegistry, final ProxyService proxyService) {
    this.backendRegistry = backendRegistry;
    this.proxyService = proxyService;
  }

  @Override
  public Role role() {
    return Role.APPLE;
  }

  @Override
  public String label() {
    return "Apple Foundation Model (on device)";
  }

  /**
   * Answers a text-only protocol's prompt (Ollama, Anthropic) as one user message.
   *
   * @param decision the route decision; its model hint says which alias
   * @param sid the session id (not used: the jobs this route serves carry their own context)
   * @param prompt the prompt
   * @return the model's answer
   */
  @Override
  public String answer(final RouteDecision decision, final String sid, final String prompt) {
    final ObjectNode body = MAPPER.createObjectNode();
    body.putArray("messages").addObject().put("role", "user").put("content", prompt);
    final JsonNode choice =
        send(body, Objects.requireNonNull(decision.modelHint(), "the apple route names an alias"))
            .path("choices")
            .path(0);
    if ("content_filter".equals(choice.path("finish_reason").asText())) {
      return REFUSAL_NOTE;
    }
    return choice.path("message").path("content").asText();
  }

  @Override
  public Optional<JsonNode> passthrough(
      final JsonNode requestBody, final @Nullable String modelHint) {
    if (RouteResolver.aliasRole(modelHint) != Role.APPLE) return Optional.empty();
    return Optional.of(send(requestBody, Objects.requireNonNull(modelHint, "an apple alias")));
  }

  // Tries each backend the request fits, in order, until one answers.
  private JsonNode send(final JsonNode body, final String modelHint) {
    final boolean advanced = ADVANCED_ALIAS.equalsIgnoreCase(modelHint);
    final List<BackendEntry> healthy = new ArrayList<>(backendRegistry.findAllByRole(ALIAS));
    if (healthy.isEmpty()) {
      throw new IllegalStateException("No healthy Apple model backend (role=apple) is configured");
    }
    if (advanced) {
      healthy.sort(Comparator.comparingInt(BackendEntry::contextTokens).reversed());
    }
    final int tokens = estimatedTokens(body);
    final List<BackendEntry> fitting = healthy.stream().filter(b -> fits(b, tokens)).toList();
    if (fitting.isEmpty()) {
      final int largest = healthy.stream().mapToInt(BackendEntry::contextTokens).max().orElse(0);
      throw new IllegalArgumentException(
          "The request is too long for the Apple model: about "
              + tokens
              + " tokens with the reply, and the largest context is "
              + largest
              + " tokens");
    }
    RuntimeException last = null;
    for (final BackendEntry backend : fitting) {
      try {
        log.info(
            "Apple: ~{} tokens → backend='{}' ({} context){}",
            tokens,
            backend.id(),
            backend.contextTokens(),
            advanced ? " [advanced]" : "");
        return proxyService.forwardRawChat(body, backend, MODEL);
      } catch (RuntimeException e) {
        if (refused(e)) {
          log.info(
              "Apple: backend '{}' refused the prompt (safety guardrails); answered as"
                  + " content_filter, backend kept",
              backend.id());
          return refusal();
        }
        log.warn("Apple: backend '{}' failed: {}", backend.id(), e.getMessage());
        if (backendRegistry.findAllByRole(ALIAS).size() > 1) {
          backendRegistry.markUnhealthy(backend.id());
        } else {
          log.warn("Apple: '{}' is the last healthy Apple backend; not marking it", backend.id());
        }
        last = e;
      }
    }
    throw last;
  }

  /**
   * Whether a failure is the model's safety guardrails refusing the prompt ({@code fm serve}
   * answers HTTP 500 "The model's safety guardrails were triggered").
   *
   * @param e the failure
   * @return true for a refusal
   */
  static boolean refused(final RuntimeException e) {
    for (Throwable t = e; t != null; t = t.getCause()) {
      final String message = t.getMessage();
      if (message != null && message.toLowerCase(Locale.ROOT).contains("safety guardrails")) {
        return true;
      }
    }
    return false;
  }

  /**
   * An OpenAI chat completion with no content and {@code finish_reason: content_filter}: how
   * OpenAI-format clients learn the prompt was refused, not that the service failed.
   *
   * @return the response body
   */
  static JsonNode refusal() {
    final ObjectNode body = MAPPER.createObjectNode();
    body.put("id", "apple-refusal");
    body.put("object", "chat.completion");
    body.put("model", MODEL);
    final ObjectNode choice = body.putArray("choices").addObject();
    choice.put("index", 0);
    choice.putObject("message").put("role", "assistant").put("content", "");
    choice.put("finish_reason", "content_filter");
    return body;
  }

  private static boolean fits(final BackendEntry backend, final int tokens) {
    return backend.contextTokens() <= 0 || tokens <= backend.contextTokens();
  }

  /**
   * About how many tokens a request needs: its messages' text at {@link #BYTES_PER_TOKEN} bytes a
   * token, plus its {@code max_tokens} or {@link #REPLY_RESERVE_TOKENS} for the reply. Image parts
   * add no text.
   *
   * @param body an OpenAI-format request body
   * @return the estimate
   */
  static int estimatedTokens(final JsonNode body) {
    long bytes = 0;
    for (final JsonNode message : body.path("messages")) {
      final JsonNode content = message.path("content");
      if (content.isTextual()) {
        bytes += utf8Length(content.asText());
      }
      for (final JsonNode part : content) {
        bytes += utf8Length(part.path("text").asText(""));
      }
    }
    final int reply = body.path("max_tokens").asInt(REPLY_RESERVE_TOKENS);
    return (int) Math.ceil(bytes / BYTES_PER_TOKEN) + reply;
  }

  private static int utf8Length(final String text) {
    return text.getBytes(StandardCharsets.UTF_8).length;
  }
}
