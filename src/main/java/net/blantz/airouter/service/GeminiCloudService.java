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
 * Directly-selectable "brainiac" provider backed by Google Gemini's OpenAI-compatible API.
 *
 * <p>Uses Gemini's {@code /v1beta/openai} shim, which accepts the same OpenAI chat-completions
 * request/response shape as Groq — both run on {@link OpenAiCompatibleChatProvider}. An empty
 * answer (reasoning that used up {@code max_tokens}, or a safety block) is an error.
 *
 * <p>Disabled automatically when {@code gemini.api-key} is blank — {@link #isEnabled()} returns
 * {@code false}.
 */
@Service
public class GeminiCloudService implements CloudModel {

  private static final Logger log = LoggerFactory.getLogger(GeminiCloudService.class);

  private static final String NAME = "Gemini API";
  private static final double TEMPERATURE = 0.1;

  private final String apiKey;
  private final String model;
  private final int maxTokens;
  private final OpenAiCompatibleChatProvider direct;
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
   * @param apiKey Gemini API key (from {@code ${GEMINI_API_KEY:}})
   * @param model Gemini model ID
   * @param baseUrl Gemini OpenAI-compatible base URL
   * @param maxTokens max tokens per response; Gemini 3.x reasons before answering, so this must
   *     cover the reasoning plus the reply
   * @param timeoutSeconds per-request timeout in seconds
   * @param objectMapper shared Jackson mapper
   */
  @Autowired
  public GeminiCloudService(
      @Value("${gemini.api-key:}") String apiKey,
      @Value("${gemini.model:gemini-3.8-flash}") String model,
      @Value("${gemini.base-url:https://generativelanguage.googleapis.com/v1beta/openai}")
          String baseUrl,
      @Value("${gemini.max-tokens:16000}") int maxTokens,
      @Value("${gemini.timeout-seconds:120}") int timeoutSeconds,
      ObjectMapper objectMapper) {
    this(
        apiKey,
        model,
        baseUrl,
        maxTokens,
        Duration.ofSeconds(timeoutSeconds),
        new CloudHttp(objectMapper));
  }

  /**
   * Test constructor — injects a pre-built {@link HttpClient}.
   *
   * @param apiKey Gemini API key
   * @param model Gemini model ID
   * @param baseUrl Gemini OpenAI-compatible base URL
   * @param maxTokens max tokens per response (reasoning plus the reply)
   * @param timeout per-request timeout
   * @param objectMapper shared Jackson mapper
   * @param http pre-configured HTTP client
   */
  GeminiCloudService(
      String apiKey,
      String model,
      String baseUrl,
      int maxTokens,
      Duration timeout,
      ObjectMapper objectMapper,
      HttpClient http) {
    this(apiKey, model, baseUrl, maxTokens, timeout, new CloudHttp(http, objectMapper));
  }

  private GeminiCloudService(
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
        "GeminiCloudService: initialized — enabled={} model={} baseUrl={}",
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
    return "gemini";
  }

  @Override
  public String label() {
    return "Gemini";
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
    log.info("GeminiCloudService: generating response model={} session={}", use, sid);
    return sid == null
        ? chat(use, CloudPrompts.GENERATE_SYSTEM, List.of(), prompt, maxTokens)
        : ChatTurns.withSessionHistory(
            sessionMemoryStore,
            sid,
            prompt,
            history -> chat(use, CloudPrompts.GENERATE_SYSTEM, history, prompt, maxTokens));
  }

  /** Gemini reasons before it answers, so an instruction gets at least the configured tokens. */
  @Override
  public String instruct(
      final @Nullable String chosen, final String system, final String prompt, final int tokens) {
    return chat(
        chosen == null ? model : chosen, system, List.of(), prompt, Math.max(tokens, maxTokens));
  }

  /**
   * Generates a full response to the user's prompt using Gemini.
   *
   * @param prompt the user's message
   * @return Gemini's response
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
   * @return Gemini's response
   */
  public String generate(String prompt, String sid) {
    return generate(null, prompt, sid);
  }

  private String chat(
      String useModel, String system, List<ChatTurn> history, String userPrompt, int tokens) {
    return provider.answer(
        CloudChatRequest.of(useModel, system, history, userPrompt)
            .withMaxTokens(tokens)
            .withTemperature(TEMPERATURE));
  }
}
