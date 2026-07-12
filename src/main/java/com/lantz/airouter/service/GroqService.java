package com.lantz.airouter.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lantz.airouter.memory.SessionMemoryStore;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ChatMessageType;
import dev.langchain4j.data.message.UserMessage;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * Fact-verification service backed by Groq's OpenAI-compatible API.
 *
 * <p>Uses a Llama model (different training lineage from Qwen) to cross-check StrongAgent
 * responses. Different model families have different blind spots, so Llama verifying Qwen output
 * catches hallucinations that a second Qwen model would miss.
 *
 * <p>Disabled automatically when {@code groq.api-key} is blank — {@link #isEnabled()} returns
 * {@code false} and {@link ClusterService} falls back to the {@code critic1Agent} verifier.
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

  private final String apiKey;
  private final String model;
  private final String baseUrl;
  private final Duration timeout;
  private final HttpClient http;

  @Autowired(required = false)
  private SessionMemoryStore sessionMemoryStore;

  void setSessionMemoryStore(SessionMemoryStore store) {
    this.sessionMemoryStore = store;
  }

  private final ObjectMapper objectMapper;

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
    this(
        apiKey,
        model,
        baseUrl,
        Duration.ofSeconds(timeoutSeconds),
        objectMapper,
        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build());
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
    this.apiKey = apiKey;
    this.model = model;
    this.baseUrl = baseUrl;
    this.timeout = timeout;
    this.objectMapper = objectMapper;
    this.http = http;
    boolean enabled = apiKey != null && !apiKey.isBlank();
    log.info("GroqService: initialized — enabled={} model={} baseUrl={}", enabled, model, baseUrl);
  }

  /**
   * Returns {@code true} when a non-blank API key is configured.
   *
   * @return {@code true} if this service can be used to make live calls
   */
  public boolean isEnabled() {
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
    return chat(VERIFY_SYSTEM, verifyPrompt, 512);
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
    return chat(CORRECT_SYSTEM, correctionPrompt, 4096);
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
    return chat(GENERATE_SYSTEM, prompt, 4096);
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
    List<ChatMessage> history =
        sessionMemoryStore != null ? sessionMemoryStore.getMessages(sid) : List.of();
    String response = chatWithHistory(GENERATE_SYSTEM, history, prompt, 4096);
    if (sessionMemoryStore != null) {
      List<ChatMessage> updated = new ArrayList<>(history);
      updated.add(UserMessage.from(prompt));
      updated.add(AiMessage.from(response));
      sessionMemoryStore.updateMessages(sid, updated);
    }
    return response;
  }

  private String chatWithHistory(
      String systemMessage, List<ChatMessage> history, String userPrompt, int maxTokens) {
    try {
      ObjectNode payload = objectMapper.createObjectNode();
      payload.put("model", model);
      payload.put("temperature", 0.1);
      payload.put("max_tokens", maxTokens);
      ArrayNode messages = payload.putArray("messages");
      messages.addObject().put("role", "system").put("content", systemMessage);
      for (ChatMessage msg : history) {
        if (msg.type() == ChatMessageType.USER) {
          messages.addObject().put("role", "user").put("content", ((UserMessage) msg).singleText());
        } else if (msg.type() == ChatMessageType.AI) {
          messages.addObject().put("role", "assistant").put("content", ((AiMessage) msg).text());
        }
      }
      messages.addObject().put("role", "user").put("content", userPrompt);
      return executeChat(payload);
    } catch (RuntimeException e) {
      throw e;
    } catch (Exception e) {
      throw new RuntimeException("Groq API call failed: " + e.getMessage(), e);
    }
  }

  private String chat(String systemMessage, String userMessage, int maxTokens) {
    try {
      ObjectNode payload = objectMapper.createObjectNode();
      payload.put("model", model);
      payload.put("temperature", 0.1);
      payload.put("max_tokens", maxTokens);
      ArrayNode messages = payload.putArray("messages");
      messages.addObject().put("role", "system").put("content", systemMessage);
      messages.addObject().put("role", "user").put("content", userMessage);
      return executeChat(payload);
    } catch (RuntimeException e) {
      throw e;
    } catch (Exception e) {
      throw new RuntimeException("Groq API call failed: " + e.getMessage(), e);
    }
  }

  private String executeChat(ObjectNode payload) throws Exception {
    HttpRequest request =
        HttpRequest.newBuilder()
            .uri(URI.create(baseUrl + "/chat/completions"))
            .header("Authorization", "Bearer " + apiKey)
            .header("Content-Type", "application/json")
            .timeout(timeout)
            .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(payload)))
            .build();

    HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
    if (response.statusCode() != 200) {
      throw new RuntimeException(
          "Groq API error (" + response.statusCode() + "): " + response.body());
    }

    JsonNode root = objectMapper.readTree(response.body());
    return root.path("choices").path(0).path("message").path("content").asText().strip();
  }
}
