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
 * Directly-selectable "brainiac" provider backed by Anthropic's cloud Messages API.
 *
 * <p>Distinct from {@code com.lantz.protocol.anthropic.AnthropicService}, which implements the
 * <em>inbound</em> Anthropic wire protocol that clients (e.g. Claude Code) speak to this router.
 * This class is an <em>outbound</em> client calling Anthropic's real cloud API — see {@link
 * GroqService} and {@link GeminiCloudService} for the sibling providers.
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
public class AnthropicCloudService {

  private static final Logger log = LoggerFactory.getLogger(AnthropicCloudService.class);

  /** Beta header that enables {@code fallbacks: "default"} (server-side refusal fallback). */
  static final String FALLBACK_BETA = "server-side-fallback-2026-07-01";

  private static final String TEXT = "text";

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
  private final String effort;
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
        apiKey,
        model,
        baseUrl,
        maxTokens,
        effort,
        Duration.ofSeconds(timeoutSeconds),
        objectMapper,
        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build());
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
    this.apiKey = apiKey;
    this.model = model;
    this.baseUrl = baseUrl;
    this.maxTokens = maxTokens;
    this.effort = effort;
    this.timeout = timeout;
    this.objectMapper = objectMapper;
    this.http = http;
    boolean enabled = apiKey != null && !apiKey.isBlank();
    log.info(
        "AnthropicCloudService: initialized — enabled={} model={} effort={} baseUrl={}",
        enabled,
        model,
        effort,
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
   * Generates a full response to the user's prompt using Anthropic's cloud API.
   *
   * @param prompt the user's message
   * @return Anthropic's response
   */
  public String generate(String prompt) {
    log.info("AnthropicCloudService: generating response model={}", model);
    return chat(List.of(), prompt);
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
    log.info(
        "AnthropicCloudService: generating response with history model={} session={}", model, sid);
    List<ChatMessage> history =
        sessionMemoryStore != null ? sessionMemoryStore.getMessages(sid) : List.of();
    String response = chat(history, prompt);
    if (sessionMemoryStore != null) {
      List<ChatMessage> updated = new ArrayList<>(history);
      updated.add(UserMessage.from(prompt));
      updated.add(AiMessage.from(response));
      sessionMemoryStore.updateMessages(sid, updated);
    }
    return response;
  }

  private String chat(List<ChatMessage> history, String userPrompt) {
    try {
      ObjectNode payload = objectMapper.createObjectNode();
      payload.put("model", model);
      payload.put("max_tokens", maxTokens);
      payload.put("system", GENERATE_SYSTEM);
      payload.put("fallbacks", "default");
      if (effort != null && !effort.isBlank()) {
        payload.putObject("output_config").put("effort", effort);
      }
      ArrayNode messages = payload.putArray("messages");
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
              .uri(URI.create(baseUrl + "/v1/messages"))
              .header("x-api-key", apiKey)
              .header("anthropic-version", "2023-06-01")
              .header("anthropic-beta", FALLBACK_BETA)
              .header("Content-Type", "application/json")
              .timeout(timeout)
              .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(payload)))
              .build();

      HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
      if (response.statusCode() != 200) {
        throw new RuntimeException(
            "Anthropic API error (" + response.statusCode() + "): " + response.body());
      }

      return extractAnswer(objectMapper.readTree(response.body()));
    } catch (RuntimeException e) {
      throw e;
    } catch (Exception e) {
      throw new RuntimeException("Anthropic API call failed: " + e.getMessage(), e);
    }
  }

  /**
   * Returns the answer text from a Messages API response: the {@code text} blocks joined, skipping
   * {@code thinking} blocks. Checks {@code stop_reason} first — a refusal, or a reply cut off by
   * {@code max_tokens} before any text, is an error rather than an empty answer.
   *
   * @param root the parsed response body
   * @return the answer text
   * @throws RuntimeException on a refusal or when the response holds no answer text
   */
  String extractAnswer(JsonNode root) {
    String stopReason = root.path("stop_reason").asText("");
    if ("refusal".equals(stopReason)) {
      throw new RuntimeException(
          "Anthropic declined the request (stop_reason=refusal, category="
              + root.path("stop_details").path("category").asText("unknown")
              + ")");
    }
    StringBuilder answer = new StringBuilder();
    for (JsonNode block : root.path("content")) {
      if (TEXT.equals(block.path("type").asText())) {
        answer.append(block.path(TEXT).asText());
      }
    }
    String text = answer.toString().strip();
    if ("max_tokens".equals(stopReason)) {
      if (text.isEmpty()) {
        throw new RuntimeException(
            "Anthropic response hit max_tokens=" + maxTokens + " before any answer text");
      }
      log.warn("AnthropicCloudService: response truncated at max_tokens={}", maxTokens);
    }
    if (text.isEmpty()) {
      throw new RuntimeException(
          "Anthropic response contained no answer text (stop_reason=" + stopReason + ")");
    }
    return text;
  }
}
