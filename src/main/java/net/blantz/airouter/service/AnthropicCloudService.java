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

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import net.blantz.airouter.cloud.CloudGate;
import net.blantz.airouter.cloud.CloudModel;
import net.blantz.airouter.memory.SessionMemoryStore;
import net.blantz.airouter.provider.ChatTurns;
import net.blantz.cloudchat.AnthropicMessagesChatProvider;
import net.blantz.cloudchat.ChatTurn;
import net.blantz.cloudchat.CloudChatProvider;
import net.blantz.cloudchat.CloudChatRequest;
import net.blantz.cloudchat.CloudHttp;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * Directly-selectable "brainiac" provider backed by Anthropic's cloud Messages API.
 *
 * <p>Distinct from {@code net.blantz.protocol.anthropic.AnthropicService}, which implements the
 * <em>inbound</em> Anthropic wire protocol that clients (e.g. Claude Code) speak to this router.
 * This class is an <em>outbound</em> client calling Anthropic's real cloud API through {@link
 * AnthropicMessagesChatProvider} — see {@link GroqService} and {@link GeminiCloudService} for the
 * sibling providers.
 *
 * <p>Disabled automatically when {@code anthropic-cloud.api-key} is blank — {@link #isEnabled()}
 * returns {@code false}.
 *
 * <p>Current Claude models (e.g. {@code claude-sonnet-5-5}) think by default, so a response can
 * start with {@code thinking} blocks: the answer is read from the {@code text} blocks, and {@code
 * max_tokens} covers thinking plus the reply. A {@code stop_reason} of {@code refusal} (a safety
 * classifier decline, HTTP 200) is raised as an error instead of returning an empty answer, and
 * requests opt into Anthropic's server-side fallback ({@code fallbacks: "default"}), which retries
 * some decline categories on another model.
 */
@Service
public class AnthropicCloudService implements CloudModel {

  private static final String NAME = "Anthropic API";

  private static final Logger log = LoggerFactory.getLogger(AnthropicCloudService.class);

  /** Beta header that enables {@code fallbacks: "default"} (server-side refusal fallback). */
  static final String FALLBACK_BETA = "server-side-fallback-2026-07-01";

  private final String apiKey;
  private final String model;
  private final int maxTokens;
  private final String effort;
  private CloudChatProvider provider;
  private String providerUrl;

  @Autowired(required = false)
  private SessionMemoryStore sessionMemoryStore;

  void setSessionMemoryStore(SessionMemoryStore store) {
    this.sessionMemoryStore = store;
  }

  /** The gate every call goes through (absent in unit tests that build the service directly). */
  private CloudGate cloudGate;

  /**
   * Routes this service's calls through the cloud gate: refused while cloud calls are off or the
   * daily budget is spent, and logged with their cost.
   *
   * @param gate the gate
   */
  @Autowired(required = false)
  void setCloudGate(final CloudGate gate) {
    this.cloudGate = gate;
    this.provider = gate.wrap(provider, providerUrl);
  }

  /**
   * Whether the cloud gate would refuse a call now (cloud calls off, or today's budget spent).
   *
   * @return {@code true} when a call would be refused
   */
  public boolean isBlocked() {
    return cloudGate != null && !cloudGate.allowed();
  }

  /**
   * Production constructor — builds its own {@link HttpClient}.
   *
   * @param apiKey Anthropic API key (from {@code ${ANTHROPIC_API_KEY:}})
   * @param model Anthropic model ID
   * @param baseUrl Anthropic API base URL
   * @param maxTokens max tokens per response (thinking plus the reply)
   * @param effort {@code output_config.effort} ({@code low}…{@code max}); blank omits it
   * @param timeoutSeconds per-request timeout in seconds
   * @param objectMapper shared Jackson mapper
   */
  @Autowired
  public AnthropicCloudService(
      @Value("${anthropic-cloud.api-key:}") String apiKey,
      @Value("${anthropic-cloud.model:claude-sonnet-5-5}") String model,
      @Value("${anthropic-cloud.base-url:https://api.anthropic.com}") String baseUrl,
      @Value("${anthropic-cloud.max-tokens:16000}") int maxTokens,
      @Value("${anthropic-cloud.effort:high}") String effort,
      @Value("${anthropic-cloud.timeout-seconds:180}") int timeoutSeconds,
      ObjectMapper objectMapper) {
    this(
        new Settings(apiKey, model, baseUrl, maxTokens, effort),
        Duration.ofSeconds(timeoutSeconds),
        new CloudHttp(objectMapper));
  }

  /**
   * Test constructor — injects a pre-built {@link HttpClient}.
   *
   * @param apiKey Anthropic API key
   * @param model Anthropic model ID
   * @param baseUrl Anthropic API base URL
   * @param maxTokens max tokens per response (thinking plus the reply)
   * @param effort {@code output_config.effort}; blank omits it
   * @param timeout per-request timeout
   * @param objectMapper shared Jackson mapper
   * @param http pre-configured HTTP client
   */
  AnthropicCloudService(
      String apiKey,
      String model,
      String baseUrl,
      int maxTokens,
      String effort,
      Duration timeout,
      ObjectMapper objectMapper,
      HttpClient http) {
    this(
        new Settings(apiKey, model, baseUrl, maxTokens, effort),
        timeout,
        new CloudHttp(http, objectMapper));
  }

  private AnthropicCloudService(Settings settings, Duration timeout, CloudHttp http) {
    this.apiKey = settings.apiKey();
    this.model = settings.model();
    this.maxTokens = settings.maxTokens();
    this.effort = settings.effort();
    this.provider =
        new AnthropicMessagesChatProvider(
            NAME,
            settings.baseUrl() + "/v1/messages",
            apiKey,
            timeout,
            Map.of("anthropic-beta", FALLBACK_BETA),
            http);
    this.providerUrl = settings.baseUrl() + "/v1/messages";
    log.info(
        "AnthropicCloudService: initialized — enabled={} model={} effort={} baseUrl={}",
        hasKey(apiKey),
        model,
        effort,
        settings.baseUrl());
  }

  /** The {@code anthropic-cloud.*} settings besides the timeout. */
  private record Settings(
      String apiKey, String model, String baseUrl, int maxTokens, String effort) {}

  /**
   * Returns {@code true} when a non-blank API key is configured.
   *
   * @return {@code true} if this service can be used to make live calls
   */
  @Override
  public boolean isEnabled() {
    return hasKey(apiKey);
  }

  private static boolean hasKey(final String apiKey) {
    return apiKey != null && !apiKey.isBlank();
  }

  @Override
  public String key() {
    return "anthropic";
  }

  @Override
  public String label() {
    return "Claude";
  }

  @Override
  public String providerName() {
    return NAME;
  }

  @Override
  public String model() {
    return model;
  }

  @Override
  public String generate(
      final @Nullable String chosen, final String prompt, final @Nullable String sid) {
    final String use = chosen == null ? model : chosen;
    log.info("AnthropicCloudService: generating response model={} session={}", use, sid);
    return sid == null
        ? chat(use, CloudPrompts.GENERATE_SYSTEM, List.of(), prompt, maxTokens)
        : ChatTurns.withSessionHistory(
            sessionMemoryStore,
            sid,
            prompt,
            history -> chat(use, CloudPrompts.GENERATE_SYSTEM, history, prompt, maxTokens));
  }

  /** Claude thinks before it answers, so an instruction gets at least the configured tokens. */
  @Override
  public String instruct(
      final @Nullable String chosen, final String system, final String prompt, final int tokens) {
    return chat(
        chosen == null ? model : chosen, system, List.of(), prompt, Math.max(tokens, maxTokens));
  }

  /**
   * Generates a full response to the user's prompt using Anthropic's cloud API.
   *
   * @param prompt the user's message
   * @return Anthropic's response
   */
  public String generate(String prompt) {
    return generate(null, prompt, null);
  }

  /**
   * Generates a response with full conversation history for the given session. Reads prior turns
   * from {@link SessionMemoryStore} and writes the new user/assistant pair back after a successful
   * response.
   *
   * @param prompt the user's message
   * @param sid session ID used to look up and update conversation history
   * @return Anthropic's response
   */
  public String generate(String prompt, String sid) {
    return generate(null, prompt, sid);
  }

  private String chat(
      String useModel, String system, List<ChatTurn> history, String userPrompt, int tokens) {
    CloudChatRequest request =
        CloudChatRequest.of(useModel, system, history, userPrompt)
            .withMaxTokens(tokens)
            .withExtra("fallbacks", "default");
    if (effort != null && !effort.isBlank()) {
      request = request.withExtra("output_config", Map.of("effort", effort));
    }
    return provider.answer(request);
  }
}
