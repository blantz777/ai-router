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
import net.blantz.cloudchat.ChatTurn;
import net.blantz.cloudchat.CloudChatProvider;
import net.blantz.cloudchat.CloudChatRequest;
import net.blantz.cloudchat.CloudHttp;
import net.blantz.cloudchat.OpenAiCompatibleChatProvider;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * OpenRouter (Ai-router#54): one key for many hosted models, among them free ones (ids ending in
 * {@code :free}) of other families than the cluster's own. A member of the cloud chains ({@link
 * net.blantz.airouter.cloud.CloudChain}), where an entry names the model ({@code
 * openrouter:z-ai/glm-5.3:free}), and directly selectable as {@code openrouter}.
 *
 * <p>OpenAI-compatible, on {@link OpenAiCompatibleChatProvider}. The free models are often busy for
 * a few seconds (HTTP 429 with a short {@code Retry-After}) and think before they answer, so {@code
 * openrouter.max-tokens} must cover the thinking and the reply. {@code openrouter.data-collection}
 * ({@code deny} or {@code allow}; blank leaves it to the account's privacy settings) is sent as the
 * request's {@code provider.data_collection}: with {@code deny} only hosts that keep no prompts
 * answer, which rules the free models out.
 *
 * <p>Disabled automatically when {@code openrouter.api-key} is blank — {@link #isEnabled()} returns
 * {@code false}.
 */
@Service
public class OpenRouterService implements CloudModel {

  private static final Logger log = LoggerFactory.getLogger(OpenRouterService.class);

  private static final String NAME = "OpenRouter API";
  private static final double TEMPERATURE = 0.1;

  private final String apiKey;
  private final String model;
  private final int maxTokens;
  private String dataCollection = "";
  private final OpenAiCompatibleChatProvider direct;
  private CloudChatProvider provider;
  private String providerUrl;

  private SessionMemoryStore sessionMemoryStore;

  /**
   * Sets the store that holds each session's turns (absent in unit tests without history).
   *
   * @param store the session store
   */
  @Autowired(required = false)
  void setSessionMemoryStore(final SessionMemoryStore store) {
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
    this.provider =
        gate.wrap(direct.withFirstTokenTimeout(gate.firstTokenFor(providerUrl)), providerUrl);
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
   * @param apiKey OpenRouter API key ({@code openrouter.api-key})
   * @param model the model asked when a chain names none
   * @param baseUrl OpenRouter API base URL
   * @param maxTokens max tokens per response; the free models think before answering, so this must
   *     cover the reasoning plus the reply
   * @param dataCollection {@code deny} or {@code allow} for {@code provider.data_collection}; blank
   *     leaves it to the account
   * @param timeoutSeconds per-request timeout in seconds
   * @param objectMapper shared Jackson mapper
   */
  @Autowired
  public OpenRouterService(
      @Value("${openrouter.api-key:}") String apiKey,
      @Value("${openrouter.model:nvidia/nemotron-3.5-super-vl:free}") String model,
      @Value("${openrouter.base-url:https://openrouter.ai/api/v1}") String baseUrl,
      @Value("${openrouter.max-tokens:8000}") int maxTokens,
      @Value("${openrouter.data-collection:}") String dataCollection,
      @Value("${openrouter.timeout-seconds:120}") int timeoutSeconds,
      ObjectMapper objectMapper) {
    this(
        apiKey,
        model,
        baseUrl,
        maxTokens,
        Duration.ofSeconds(timeoutSeconds),
        new CloudHttp(objectMapper));
    setDataCollection(dataCollection);
  }

  /**
   * Sets what hosts may do with prompts ({@code openrouter.data-collection}).
   *
   * @param policy {@code deny} or {@code allow}; blank or {@code null} sends nothing, so the
   *     account's privacy settings decide
   */
  final void setDataCollection(final @Nullable String policy) {
    this.dataCollection = policy == null ? "" : policy.strip();
  }

  /**
   * Test constructor — injects a pre-built {@link HttpClient}.
   *
   * @param apiKey OpenRouter API key
   * @param model the model asked when a chain names none
   * @param baseUrl OpenRouter API base URL
   * @param maxTokens max tokens per response (reasoning plus the reply)
   * @param timeout per-request timeout
   * @param objectMapper shared Jackson mapper
   * @param http pre-configured HTTP client
   */
  OpenRouterService(
      String apiKey,
      String model,
      String baseUrl,
      int maxTokens,
      Duration timeout,
      ObjectMapper objectMapper,
      HttpClient http) {
    this(apiKey, model, baseUrl, maxTokens, timeout, new CloudHttp(http, objectMapper));
  }

  private OpenRouterService(
      String apiKey,
      String model,
      String baseUrl,
      int maxTokens,
      Duration timeout,
      CloudHttp http) {
    this.apiKey = apiKey;
    this.model = model;
    this.maxTokens = maxTokens;
    this.direct =
        new OpenAiCompatibleChatProvider(
            NAME, baseUrl + "/chat/completions", apiKey, timeout, http);
    this.provider = direct;
    this.providerUrl = baseUrl + "/chat/completions";
    log.info(
        "OpenRouterService: initialized — enabled={} model={} baseUrl={}",
        hasKey(apiKey),
        model,
        baseUrl);
  }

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
    return "openrouter";
  }

  @Override
  public String label() {
    return "OpenRouter";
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
    log.info("OpenRouterService: generating response model={} session={}", use, sid);
    return sid == null
        ? chat(use, CloudPrompts.GENERATE_SYSTEM, List.of(), prompt, maxTokens)
        : ChatTurns.withSessionHistory(
            sessionMemoryStore,
            sid,
            prompt,
            history -> chat(use, CloudPrompts.GENERATE_SYSTEM, history, prompt, maxTokens));
  }

  /** The models think before they answer, so an instruction gets at least the configured tokens. */
  @Override
  public String instruct(
      final @Nullable String chosen, final String system, final String prompt, final int tokens) {
    return chat(
        chosen == null ? model : chosen, system, List.of(), prompt, Math.max(tokens, maxTokens));
  }

  /**
   * Generates a full response to the user's prompt using OpenRouter.
   *
   * @param prompt the user's message
   * @return the model's response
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
   * @return the model's response
   */
  public String generate(String prompt, String sid) {
    return generate(null, prompt, sid);
  }

  private String chat(
      String useModel, String system, List<ChatTurn> history, String userPrompt, int tokens) {
    CloudChatRequest request =
        CloudChatRequest.of(useModel, system, history, userPrompt)
            .withMaxTokens(tokens)
            .withTemperature(TEMPERATURE);
    if (!dataCollection.isEmpty()) {
      request = request.withExtra("provider", Map.of("data_collection", dataCollection));
    }
    return provider.answer(request);
  }
}
