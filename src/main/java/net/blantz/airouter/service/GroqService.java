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
 * Fact-verification service backed by Groq's OpenAI-compatible API (an {@link
 * OpenAiCompatibleChatProvider}).
 *
 * <p>A member of the cloud chains ({@link net.blantz.airouter.cloud.CloudChain}): the verification
 * pass asks it to cross-check StrongAgent responses with a model of another family than the one
 * that answered, since different families have different blind spots.
 *
 * <p>Disabled automatically when {@code groq.api-key} is blank — {@link #isEnabled()} returns
 * {@code false} and a chain passes it over.
 */
@Service
public class GroqService implements CloudModel {

  private static final Logger log = LoggerFactory.getLogger(GroqService.class);

  private static final String GENERATE_SYSTEM =
      """
          You are a highly capable assistant specialising in complex analysis, reasoning, and \
          detailed explanations. Answer thoroughly and precisely.

          Rules:
          - Respond with your actual answer only. Never include phrases like "Here's an example of \
          how you could respond" or any meta-commentary about your response.
          - Do not show example responses or hypothetical responses — just give your real answer.
          - Do not describe what you are about to do; just do it.
          - Do not mention that you are an AI or a language model unless directly asked.
          - For technical questions, be specific: include relevant details, trade-offs, and caveats.
          - Never invent specific facts: do not fabricate names, dates, version numbers, URLs, \
          statistics, or technical details you are not certain of. If you do not know something \
          with confidence, say so directly rather than guessing.
          - For any factual claim you are not fully certain of, qualify it explicitly — use phrases \
          like "I believe", "typically", or "you may want to verify this" rather than stating \
          uncertain facts as definitive truth.
          """;

  private static final String NAME = "Groq API";

  /** Sampling temperature for every Groq call. */
  static final double TEMPERATURE = 0.1;

  private static final int LONG_MAX_TOKENS = 4096;

  private final String apiKey;
  private final String model;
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
   * @param apiKey Groq API key (from {@code ${GROQ_API_KEY:}})
   * @param model Groq model ID to use for verification
   * @param baseUrl Groq API base URL
   * @param timeoutSeconds per-request timeout in seconds
   * @param objectMapper shared Jackson mapper
   */
  @Autowired
  public GroqService(
      @Value("${groq.api-key:}") String apiKey,
      @Value("${groq.verify-model:qwen/qwen3.8-27b}") String model,
      @Value("${groq.base-url:https://api.groq.com/openai/v1}") String baseUrl,
      @Value("${groq.timeout-seconds:60}") int timeoutSeconds,
      ObjectMapper objectMapper) {
    this(apiKey, model, baseUrl, Duration.ofSeconds(timeoutSeconds), new CloudHttp(objectMapper));
  }

  /**
   * Test constructor — injects a pre-built {@link HttpClient}.
   *
   * @param apiKey Groq API key
   * @param model Groq model ID
   * @param baseUrl Groq API base URL
   * @param timeout per-request timeout
   * @param objectMapper shared Jackson mapper
   * @param http pre-configured HTTP client
   */
  GroqService(
      String apiKey,
      String model,
      String baseUrl,
      Duration timeout,
      ObjectMapper objectMapper,
      HttpClient http) {
    this(apiKey, model, baseUrl, timeout, new CloudHttp(http, objectMapper));
  }

  private GroqService(
      String apiKey, String model, String baseUrl, Duration timeout, CloudHttp http) {
    this.apiKey = apiKey;
    this.model = model;
    this.direct =
        new OpenAiCompatibleChatProvider(
            NAME, baseUrl + "/chat/completions", apiKey, timeout, http);
    this.provider = direct;
    this.providerUrl = baseUrl + "/chat/completions";
    log.info(
        "GroqService: initialized — enabled={} model={} baseUrl={}",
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
    return "groq";
  }

  @Override
  public String label() {
    return "Groq";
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
    log.info("GroqService: generating response model={} session={}", use, sid);
    return sid == null
        ? chat(use, GENERATE_SYSTEM, List.of(), prompt, LONG_MAX_TOKENS)
        : ChatTurns.withSessionHistory(
            sessionMemoryStore,
            sid,
            prompt,
            history -> chat(use, GENERATE_SYSTEM, history, prompt, LONG_MAX_TOKENS));
  }

  @Override
  public String instruct(
      final @Nullable String chosen,
      final String system,
      final String prompt,
      final int maxTokens) {
    return chat(chosen == null ? model : chosen, system, List.of(), prompt, maxTokens);
  }

  /**
   * Generates a full response to the user's prompt using Groq (Llama). Used as the primary
   * StrongAgent replacement when a Groq API key is configured.
   *
   * @param prompt the user's message
   * @return Groq's response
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
   * @return Groq's response
   */
  public String generate(String prompt, String sid) {
    return generate(null, prompt, sid);
  }

  private String chat(
      String useModel,
      String systemMessage,
      List<ChatTurn> history,
      String userPrompt,
      int maxTokens) {
    return provider.answer(
        CloudChatRequest.of(useModel, systemMessage, history, userPrompt)
            .withMaxTokens(maxTokens)
            .withTemperature(TEMPERATURE));
  }
}
