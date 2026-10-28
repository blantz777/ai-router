package com.lantz.airouter.provider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lantz.airouter.registry.BackendEntry;
import com.lantz.airouter.registry.BackendType;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Forwards a prompt to a non-Ollama backend and returns the response text.
 *
 * <p>Handles {@link BackendType#OPENAI}, {@link BackendType#ANTHROPIC}, and {@link
 * BackendType#OLLAMA} backends using synchronous (non-streaming) HTTP calls; the full response is
 * buffered before returning. Streaming passthrough is a future enhancement.
 *
 * <p>{@link BackendType#GEMINI} forwarding is not yet implemented.
 *
 * <p>Called by {@code ClusterService.dispatchToBackend()} when the resolved backend model is not
 * the backend's primary model (i.e. direct forwarding is required rather than routing through a
 * LangChain4j specialist agent).
 */
@Service
public class ProxyService {

  private static final Logger log = LoggerFactory.getLogger(ProxyService.class);

  private static final String MODEL = "model";
  private static final String REASONING_EFFORT = "reasoning_effort";
  private static final String MESSAGES = "messages";
  private static final String CONTENT = "content";
  private static final String CONTENT_TYPE = "Content-Type";
  private static final String APPLICATION_JSON = "application/json";

  private final HttpClient http;
  private final ObjectMapper mapper = new ObjectMapper();

  /** Creates a {@code ProxyService} and initializes the shared HTTP client. */
  public ProxyService() {
    this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
  }

  /**
   * Forwards a plain-text prompt to the external backend and returns the assistant's text response.
   *
   * @param prompt the user prompt to send
   * @param backend resolved backend configuration (type, url, apiKey)
   * @param modelName the exact model name to request from the backend
   * @param sessionId session identifier (not sent to external provider; reserved for future memory
   *     integration)
   * @return the response text from the external backend
   * @throws RuntimeException if the backend returns a non-200 response or the response cannot be
   *     parsed
   */
  public String forward(String prompt, BackendEntry backend, String modelName, String sessionId) {
    log.info(
        "ProxyService: forwarding to backend='{}' model='{}' session={}",
        backend.id(),
        modelName,
        sessionId);
    long t = System.currentTimeMillis();

    String result =
        switch (backend.type()) {
          case OPENAI -> forwardOpenAi(prompt, backend, modelName);
          case ANTHROPIC -> forwardAnthropic(prompt, backend, modelName);
          case GEMINI ->
              throw new UnsupportedOperationException(
                  "Gemini backend proxy is not yet implemented; use type=openai with Google's "
                      + "OpenAI-compatible shim at generativelanguage.googleapis.com/v1beta/openai/");
          case OLLAMA -> forwardOllama(prompt, backend, modelName);
        };

    log.info(
        "ProxyService: backend='{}' responded in {}ms",
        backend.id(),
        System.currentTimeMillis() - t);
    return result;
  }

  // ── OpenAI-compatible (Groq, DeepSeek, Together AI, real OpenAI, …) ──────

  private String forwardOpenAi(String prompt, BackendEntry backend, String modelName) {
    try {
      String body =
          mapper.writeValueAsString(
              Map.of(MODEL, modelName, MESSAGES, List.of(Map.of("role", "user", CONTENT, prompt))));

      HttpRequest req =
          HttpRequest.newBuilder()
              .uri(URI.create(backend.url() + "/chat/completions"))
              .header(CONTENT_TYPE, APPLICATION_JSON)
              .header("Authorization", "Bearer " + backend.apiKey())
              .timeout(parseDuration(backend.timeout()))
              .POST(HttpRequest.BodyPublishers.ofString(body))
              .build();

      HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
      if (resp.statusCode() != 200) {
        throw new RuntimeException(
            "HTTP "
                + resp.statusCode()
                + ": "
                + resp.body().substring(0, Math.min(300, resp.body().length())));
      }

      return mapper
          .readTree(resp.body())
          .path("choices")
          .path(0)
          .path("message")
          .path(CONTENT)
          .asText();

    } catch (RuntimeException e) {
      throw e;
    } catch (Exception e) {
      throw new RuntimeException(
          "OpenAI proxy to '" + backend.id() + "' failed: " + e.getMessage(), e);
    }
  }

  // ── Anthropic ─────────────────────────────────────────────────────────────

  private String forwardAnthropic(String prompt, BackendEntry backend, String modelName) {
    try {
      String body =
          mapper.writeValueAsString(
              Map.of(
                  MODEL,
                  modelName,
                  "max_tokens",
                  4096,
                  MESSAGES,
                  List.of(Map.of("role", "user", CONTENT, prompt))));

      HttpRequest req =
          HttpRequest.newBuilder()
              .uri(URI.create(backend.url() + "/v1/messages"))
              .header(CONTENT_TYPE, APPLICATION_JSON)
              .header("x-api-key", backend.apiKey())
              .header("anthropic-version", "2023-06-01")
              .timeout(parseDuration(backend.timeout()))
              .POST(HttpRequest.BodyPublishers.ofString(body))
              .build();

      HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
      if (resp.statusCode() != 200) {
        throw new RuntimeException(
            "HTTP "
                + resp.statusCode()
                + ": "
                + resp.body().substring(0, Math.min(300, resp.body().length())));
      }

      // Anthropic response: {"content":[{"type":"text","text":"..."}],...}
      return mapper.readTree(resp.body()).path(CONTENT).path(0).path("text").asText();

    } catch (RuntimeException e) {
      throw e;
    } catch (Exception e) {
      throw new RuntimeException(
          "Anthropic proxy to '" + backend.id() + "' failed: " + e.getMessage(), e);
    }
  }

  // ── Ollama ────────────────────────────────────────────────────────────────

  private String forwardOllama(String prompt, BackendEntry backend, String modelName) {
    try {
      String body =
          mapper.writeValueAsString(
              Map.of(
                  MODEL,
                  modelName,
                  MESSAGES,
                  List.of(Map.of("role", "user", CONTENT, prompt)),
                  "stream",
                  false));

      HttpRequest req =
          HttpRequest.newBuilder()
              .uri(URI.create(backend.url() + "/api/chat"))
              .header(CONTENT_TYPE, APPLICATION_JSON)
              .timeout(parseDuration(backend.timeout()))
              .POST(HttpRequest.BodyPublishers.ofString(body))
              .build();

      HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
      if (resp.statusCode() != 200) {
        throw new RuntimeException(
            "HTTP "
                + resp.statusCode()
                + ": "
                + resp.body().substring(0, Math.min(300, resp.body().length())));
      }

      return mapper.readTree(resp.body()).path("message").path(CONTENT).asText();

    } catch (RuntimeException e) {
      throw e;
    } catch (Exception e) {
      throw new RuntimeException(
          "Ollama proxy to '" + backend.id() + "' failed: " + e.getMessage(), e);
    }
  }

  // ── Raw multimodal passthrough (vision) ─────────────────────────────────────

  /**
   * Forwards a full OpenAI-format chat-completion request body verbatim — including any {@code
   * image_url} content blocks — to an Ollama backend's native OpenAI-compatible endpoint, and
   * returns the raw response unmodified.
   *
   * <p>Unlike {@link #forward}, this never extracts a plain-text prompt: the request body's {@code
   * model} field is rewritten to the backend's real model tag (the client sends a routing alias
   * such as {@code "vision"}), everything else is forwarded byte-for-byte, and Ollama's own
   * OpenAI-compatible {@code /v1/chat/completions} endpoint does the multimodal handling.
   *
   * <p>Thinking is turned off ({@code reasoning_effort: "none"}) unless the client set {@code
   * reasoning_effort} itself: the vision model (qwen3.6) reasons by default, which roughly tripled
   * OCR latency in testing without improving the extraction. Ollama's OpenAI endpoint ignores
   * {@code think: false}, so {@code reasoning_effort} is the switch that works there; models
   * without thinking accept and ignore it.
   *
   * @param requestBody the original OpenAI-format request body
   * @param backend the resolved vision backend
   * @return the backend's raw JSON response
   * @throws RuntimeException if the backend returns a non-200 response or the call fails
   */
  public JsonNode forwardRawOpenAi(JsonNode requestBody, BackendEntry backend) {
    log.info("ProxyService: raw multimodal passthrough → backend='{}'", backend.id());
    long t = System.currentTimeMillis();
    try {
      ObjectNode body = ((ObjectNode) requestBody).deepCopy();
      body.put(MODEL, backend.defaultModel());
      if (!body.has(REASONING_EFFORT)) {
        body.put(REASONING_EFFORT, "none");
      }

      HttpRequest req =
          HttpRequest.newBuilder()
              .uri(URI.create(backend.url() + "/v1/chat/completions"))
              .header(CONTENT_TYPE, APPLICATION_JSON)
              .timeout(parseDuration(backend.timeout()))
              .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)))
              .build();

      HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
      if (resp.statusCode() != 200) {
        throw new RuntimeException(
            "HTTP "
                + resp.statusCode()
                + ": "
                + resp.body().substring(0, Math.min(300, resp.body().length())));
      }
      log.info(
          "ProxyService: backend='{}' raw passthrough responded in {}ms",
          backend.id(),
          System.currentTimeMillis() - t);
      return mapper.readTree(resp.body());
    } catch (RuntimeException e) {
      throw e;
    } catch (Exception e) {
      throw new RuntimeException(
          "Raw multimodal passthrough to '" + backend.id() + "' failed: " + e.getMessage(), e);
    }
  }

  // ── Helpers ───────────────────────────────────────────────────────────────

  private Duration parseDuration(String value) {
    if (value != null && value.endsWith("s")) {
      try {
        return Duration.ofSeconds(Long.parseLong(value.substring(0, value.length() - 1)));
      } catch (NumberFormatException ignored) {
        // falls thru to default
      }
    }
    return Duration.ofSeconds(120);
  }
}
