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
import net.blantz.airouter.memory.SessionMemoryStore;
import net.blantz.airouter.provider.ChatTurns;
import net.blantz.cloudchat.ChatTurn;
import net.blantz.cloudchat.CloudChatProvider;
import net.blantz.cloudchat.CloudChatRequest;
import net.blantz.cloudchat.CloudHttp;
import net.blantz.cloudchat.OpenAiCompatibleChatProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * Fact-verification service backed by Groq's OpenAI-compatible API (an {@link
 * OpenAiCompatibleChatProvider}).
 *
 * <p>Uses a Llama model (different training lineage from Qwen) to cross-check StrongAgent
 * responses. Different model families have different blind spots, so Llama verifying Qwen output
 * catches hallucinations that a second Qwen model would miss.
 *
 * <p>Disabled automatically when {@code groq.api-key} is blank — {@link #isEnabled()} returns
 * {@code false} and {@link AnswerVerifier} falls back to the {@code critic1Agent} verifier.
 */
@Service
public class GroqService {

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

  private static final String VERIFY_SYSTEM =
      """
          You are a critical fact-checker. Your job is to identify claims in a response that are
          likely wrong, outdated, invented, or unverifiable.

          Rules:
          - Be skeptical by default. A confident tone is not evidence of accuracy.
          - Flag any specific claim (name, date, version, statistic, URL, fact) you cannot
            independently confirm from your training knowledge.
          - If you are uncertain whether a claim is correct, flag it — do not give it the benefit
            of the doubt.
          - Reply with ONLY:
            - The single word VERIFIED if every specific claim appears accurate and well-grounded
            - Or a short bulleted list of the specific claims that should be double-checked
          - Do not explain your reasoning. Do not add preamble. Just the verdict or the list.
          """;

  private static final String CORRECT_SYSTEM =
      """
          You are a response editor. You will be given an original question, a response that
          contains one or more questionable factual claims, and a list of those specific claims.

          Your job:
          - Rewrite the response to fix or qualify each flagged claim.
          - If you can confirm the correct fact, replace the wrong claim with the right one.
          - If you cannot confirm the correct fact, rewrite the claim to express uncertainty
            (e.g. "I believe", "typically", "you may want to verify this").
          - Do not change anything that was not flagged. Keep the tone, structure, and length
            of the original response as close as possible.
          - Return only the corrected response. No preamble, no commentary.
          """;

  /** Sampling temperature for every Groq call. */
  static final double TEMPERATURE = 0.1;

  private static final int VERIFY_MAX_TOKENS = 512;
  private static final int LONG_MAX_TOKENS = 4096;

  private final String apiKey;
  private final String model;
  private final String baseUrl;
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
   * @param apiKey Groq API key (from {@code ${GROQ_API_KEY:}})
   * @param model Groq model ID to use for verification
   * @param baseUrl Groq API base URL
   * @param timeoutSeconds per-request timeout in seconds
   * @param objectMapper shared Jackson mapper
   */
  @Autowired
  public GroqService(
      @Value("${groq.api-key:}") String apiKey,
      @Value("${groq.verify-model:llama-3.3-70b-versatile}") String model,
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
    this.baseUrl = baseUrl;
    this.provider =
        new OpenAiCompatibleChatProvider(
            "Groq API", baseUrl + "/chat/completions", apiKey, timeout, http);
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
  public boolean isEnabled() {
    return hasKey(apiKey);
  }

  private static boolean hasKey(final String apiKey) {
    return apiKey != null && !apiKey.isBlank();
  }

  /**
   * Asks Groq to fact-check a StrongAgent response.
   *
   * @param verifyPrompt pre-formatted prompt containing the question and response to check
   * @return {@code "VERIFIED"} or a bulleted list of flagged claims
   */
  public String verify(String verifyPrompt) {
    log.debug("GroqService.verify: calling {} model={}", baseUrl, model);
    return chat(VERIFY_SYSTEM, List.of(), verifyPrompt, VERIFY_MAX_TOKENS);
  }

  /**
   * Asks Groq to rewrite a response to fix or qualify specific flagged claims.
   *
   * @param correctionPrompt pre-formatted prompt containing the original question, response, and
   *     flagged claims
   * @return the corrected full response
   */
  public String correct(String correctionPrompt) {
    log.debug("GroqService.correct: calling {} model={}", baseUrl, model);
    return chat(CORRECT_SYSTEM, List.of(), correctionPrompt, LONG_MAX_TOKENS);
  }

  /**
   * Generates a full response to the user's prompt using Groq (Llama). Used as the primary
   * StrongAgent replacement when a Groq API key is configured.
   *
   * @param prompt the user's message
   * @return Groq's response
   */
  public String generate(String prompt) {
    log.info("GroqService: generating response model={}", model);
    return chat(GENERATE_SYSTEM, List.of(), prompt, LONG_MAX_TOKENS);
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
    log.info("GroqService: generating response with history model={} session={}", model, sid);
    return ChatTurns.withSessionHistory(
        sessionMemoryStore,
        sid,
        prompt,
        history -> chat(GENERATE_SYSTEM, history, prompt, LONG_MAX_TOKENS));
  }

  private String chat(
      String systemMessage, List<ChatTurn> history, String userPrompt, int maxTokens) {
    return provider.answer(
        CloudChatRequest.of(model, systemMessage, history, userPrompt)
            .withMaxTokens(maxTokens)
            .withTemperature(TEMPERATURE));
  }
}
