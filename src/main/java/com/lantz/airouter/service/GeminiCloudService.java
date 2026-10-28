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
 * Directly-selectable "brainiac" provider backed by Google Gemini's OpenAI-compatible API.
 *
 * <p>Uses Gemini's {@code /v1beta/openai} shim, which accepts the same OpenAI chat-completions
 * request/response shape as Groq — see {@link GroqService} for the sibling implementation.
 *
 * <p>Disabled automatically when {@code gemini.api-key} is blank — {@link #isEnabled()} returns
 * {@code false}.
 */
@Service
public class GeminiCloudService {

  private static final Logger log = LoggerFactory.getLogger(GeminiCloudService.class);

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
          """;

  private final String apiKey;
  private final String model;
  private final String baseUrl;
  private final int maxTokens;
  private final Duration timeout;
  private final HttpClient http;
  private final ObjectMapper objectMapper;

  @Autowired(required = false)
  private SessionMemoryStore sessionMemoryStore;

  void setSessionMemoryStore(SessionMemoryStore store) {
    this.sessionMemoryStore = store;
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
        objectMapper,
        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build());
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
    this.apiKey = apiKey;
    this.model = model;
    this.baseUrl = baseUrl;
    this.maxTokens = maxTokens;
    this.timeout = timeout;
    this.objectMapper = objectMapper;
    this.http = http;
    boolean enabled = apiKey != null && !apiKey.isBlank();
    log.info(
        "GeminiCloudService: initialized — enabled={} model={} baseUrl={}",
        enabled,
        model,
        baseUrl);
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
   * Generates a full response to the user's prompt using Gemini.
   *
   * @param prompt the user's message
   * @return Gemini's response
   */
  public String generate(String prompt) {
    log.info("GeminiCloudService: generating response model={}", model);
    return chat(GENERATE_SYSTEM, List.of(), prompt);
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
    log.info(
        "GeminiCloudService: generating response with history model={} session={}", model, sid);
    List<ChatMessage> history =
        sessionMemoryStore != null ? sessionMemoryStore.getMessages(sid) : List.of();
    String response = chat(GENERATE_SYSTEM, history, prompt);
    if (sessionMemoryStore != null) {
      List<ChatMessage> updated = new ArrayList<>(history);
      updated.add(UserMessage.from(prompt));
      updated.add(AiMessage.from(response));
      sessionMemoryStore.updateMessages(sid, updated);
    }
    return response;
  }

  private String chat(String systemMessage, List<ChatMessage> history, String userPrompt) {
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
            "Gemini API error (" + response.statusCode() + "): " + response.body());
      }

      JsonNode choice = objectMapper.readTree(response.body()).path("choices").path(0);
      String answer = choice.path("message").path("content").asText("").strip();
      if (answer.isEmpty()) {
        // Reasoning that uses up max_tokens, or a safety block, leaves content empty.
        throw new RuntimeException(
            "Gemini response contained no answer text (finish_reason="
                + choice.path("finish_reason").asText("unknown")
                + ")");
      }
      return answer;
    } catch (RuntimeException e) {
      throw e;
    } catch (Exception e) {
      throw new RuntimeException("Gemini API call failed: " + e.getMessage(), e);
    }
  }
}
