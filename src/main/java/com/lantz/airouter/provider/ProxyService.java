package com.lantz.airouter.provider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lantz.airouter.cloud.CloudGate;
import com.lantz.airouter.registry.BackendEntry;
import com.lantz.airouter.registry.BackendType;
import com.lantz.cloudchat.AnthropicMessagesChatProvider;
import com.lantz.cloudchat.CloudChatProvider;
import com.lantz.cloudchat.CloudChatRequest;
import com.lantz.cloudchat.CloudHttp;
import com.lantz.cloudchat.OpenAiCompatibleChatProvider;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * Forwards a prompt to a non-Ollama backend and returns the response text.
 *
 * <p>Handles {@link BackendType#OPENAI}, {@link BackendType#ANTHROPIC}, and {@link
 * BackendType#OLLAMA} backends using synchronous (non-streaming) HTTP calls; the full response is
 * buffered before returning. Streaming passthrough is a future enhancement. OpenAI and Anthropic
 * backends go through the shared {@link CloudChatProvider} implementations; all calls share one
 * {@link CloudHttp} (one HTTP client, one error format).
 *
 * <p>{@link BackendType#GEMINI} forwarding is not yet implemented.
 *
 * <p>Called by {@code RegistryDispatcher.dispatchToBackend()} when the resolved backend model is
 * not the backend's primary model (i.e. direct forwarding is required rather than routing through a
 * LangChain4j specialist agent).
 */
@Service
public class ProxyService {

  private static final Logger log = LoggerFactory.getLogger(ProxyService.class);

  private static final String MODEL = "model";
  private static final String REASONING_EFFORT = "reasoning_effort";

  /** Request timeout used when a backend's {@code timeout} is not of the form {@code "Ns"}. */
  static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(120);

  private final CloudHttp http;

  /** Every call off the LAN goes through it (absent in unit tests that build the service). */
  private CloudGate cloudGate;

  /** Creates a {@code ProxyService} and initializes the shared HTTP client. */
  public ProxyService() {
    this.http = new CloudHttp(new ObjectMapper());
  }

  /**
   * Routes calls to backends outside the LAN through the cloud gate.
   *
   * @param gate the gate
   */
  @Autowired(required = false)
  void setCloudGate(final CloudGate gate) {
    this.cloudGate = gate;
  }

  private CloudChatProvider gated(final CloudChatProvider provider, final String url) {
    return cloudGate == null ? provider : cloudGate.wrap(provider, url);
  }

  private JsonNode guarded(
      final String name,
      final String url,
      final String model,
      final JsonNode body,
      final Supplier<JsonNode> call) {
    return cloudGate == null
        ? call.get()
        : cloudGate.guard(name, url, model, CloudGate.tokens(body.toString()), call);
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
        CloudGate.because(
            "registry-model",
            () ->
                switch (backend.type()) {
                  case OPENAI -> forwardOpenAi(prompt, backend, modelName);
                  case ANTHROPIC -> forwardAnthropic(prompt, backend, modelName);
                  case GEMINI ->
                      throw new UnsupportedOperationException(
                          "Gemini backend proxy is not yet implemented; use type=openai with"
                              + " Google's OpenAI-compatible shim at"
                              + " generativelanguage.googleapis.com/v1beta/openai/");
                  case OLLAMA -> forwardOllama(prompt, backend, modelName);
                });

    log.info(
        "ProxyService: backend='{}' responded in {}ms",
        backend.id(),
        System.currentTimeMillis() - t);
    return result;
  }

  // ── OpenAI-compatible (Groq, DeepSeek, Together AI, real OpenAI, …) ──────

  private String forwardOpenAi(String prompt, BackendEntry backend, String modelName) {
    final String url = backend.url() + "/chat/completions";
    return gated(
            new OpenAiCompatibleChatProvider(
                "OpenAI proxy to '" + backend.id() + "'",
                url,
                backend.apiKey(),
                parseDuration(backend.timeout()),
                http),
            url)
        .answer(CloudChatRequest.of(modelName, null, List.of(), prompt));
  }

  // ── Anthropic ─────────────────────────────────────────────────────────────

  private String forwardAnthropic(String prompt, BackendEntry backend, String modelName) {
    final String url = backend.url() + "/v1/messages";
    return gated(
            new AnthropicMessagesChatProvider(
                "Anthropic proxy to '" + backend.id() + "'",
                url,
                backend.apiKey(),
                parseDuration(backend.timeout()),
                Map.of(),
                http),
            url)
        .answer(
            CloudChatRequest.of(modelName, null, List.of(), prompt)
                .withMaxTokens(AnthropicMessagesChatProvider.DEFAULT_MAX_TOKENS));
  }

  // ── Ollama ────────────────────────────────────────────────────────────────

  private String forwardOllama(String prompt, BackendEntry backend, String modelName) {
    final ObjectNode body = http.mapper().createObjectNode();
    body.put(MODEL, modelName);
    body.putArray("messages").addObject().put("role", "user").put("content", prompt);
    body.put("stream", false);
    final String name = "Ollama proxy to '" + backend.id() + "'";
    final String url = backend.url() + "/api/chat";
    return guarded(
            name,
            url,
            modelName,
            body,
            () -> http.postJson(name, url, Map.of(), body, parseDuration(backend.timeout())))
        .path("message")
        .path("content")
        .asText();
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
    final ObjectNode body = ((ObjectNode) requestBody).deepCopy();
    body.put(MODEL, backend.defaultModel());
    if (!body.has(REASONING_EFFORT)) {
      body.put(REASONING_EFFORT, "none");
    }
    final String name = "Raw multimodal passthrough to '" + backend.id() + "'";
    final String url = backend.url() + "/v1/chat/completions";
    final JsonNode response =
        CloudGate.because(
            "vision",
            () ->
                guarded(
                    name,
                    url,
                    backend.defaultModel(),
                    body,
                    () ->
                        http.postJson(
                            name, url, Map.of(), body, parseDuration(backend.timeout()))));
    log.info(
        "ProxyService: backend='{}' raw passthrough responded in {}ms",
        backend.id(),
        System.currentTimeMillis() - t);
    return response;
  }

  // ── Helpers ───────────────────────────────────────────────────────────────

  private static Duration parseDuration(String value) {
    if (value != null && value.endsWith("s")) {
      try {
        return Duration.ofSeconds(Long.parseLong(value.substring(0, value.length() - 1)));
      } catch (NumberFormatException ignored) {
        // falls thru to default
      }
    }
    return DEFAULT_TIMEOUT;
  }
}
