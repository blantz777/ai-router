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
package net.blantz.airouter.provider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;
import net.blantz.airouter.cloud.CloudGate;
import net.blantz.airouter.gate.NodeGate;
import net.blantz.airouter.gate.NodeGates;
import net.blantz.airouter.gate.Priority;
import net.blantz.airouter.registry.BackendEntry;
import net.blantz.airouter.registry.BackendType;
import net.blantz.cloudchat.AnthropicMessagesChatProvider;
import net.blantz.cloudchat.CloudChatProvider;
import net.blantz.cloudchat.CloudChatRequest;
import net.blantz.cloudchat.CloudHttp;
import net.blantz.cloudchat.OpenAiCompatibleChatProvider;
import org.jspecify.annotations.Nullable;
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

  /** Every call to an Ollama node waits in its gate (none in unit tests that build the service). */
  private NodeGates nodeGates = NodeGates.ungated();

  /**
   * Makes each call to an Ollama node wait for a slot there.
   *
   * @param gates the gates
   */
  @Autowired(required = false)
  void setNodeGates(final NodeGates gates) {
    this.nodeGates = gates;
  }

  // Runs a call to a node inside its gate; a URL that is no node's passes at once.
  private JsonNode throughGate(
      final String url,
      final @Nullable String model,
      final Priority priority,
      final Supplier<JsonNode> call) {
    try (NodeGate.Permit ignored = nodeGates.acquire(url, model, priority)) {
      return call.get();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted while waiting for " + url, e);
    }
  }

  private CloudChatProvider gated(final CloudChatProvider provider, final String url) {
    return cloudGate == null ? provider : cloudGate.wrap(provider, url);
  }

  private JsonNode guarded(
      final String name,
      final String url,
      final @Nullable String model,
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
  public String forward(
      String prompt, BackendEntry backend, @Nullable String modelName, String sessionId) {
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
                  case OPENAI ->
                      forwardOpenAi(
                          prompt, backend, Objects.requireNonNull(modelName, "a cloud model"));
                  case ANTHROPIC ->
                      forwardAnthropic(
                          prompt, backend, Objects.requireNonNull(modelName, "a cloud model"));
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
    // The backend url is the API root (no /v1), as for model discovery (GET /v1/models).
    final String url = backend.url() + "/v1/chat/completions";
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

  private String forwardOllama(String prompt, BackendEntry backend, @Nullable String modelName) {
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
            () ->
                throughGate(
                    url,
                    modelName,
                    Priority.INTERACTIVE,
                    () ->
                        http.postJson(name, url, Map.of(), body, parseDuration(backend.timeout()))))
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
    final ObjectNode body = ((ObjectNode) requestBody).deepCopy();
    body.put(MODEL, backend.defaultModel());
    if (!body.has(REASONING_EFFORT)) {
      body.put(REASONING_EFFORT, "none");
    }
    return postRaw(body, backend, backend.defaultModel(), "vision", "Raw multimodal passthrough");
  }

  /**
   * Forwards a full OpenAI-format chat-completion request body to a backend's {@code
   * /v1/chat/completions} as it is — system messages, {@code response_format}, {@code image_url}
   * parts — naming {@code model} and asking for one unstreamed answer. For Apple's {@code fm
   * serve}, which streams unless told not to and refuses {@code reasoning_effort} on its on-device
   * model, so that field is dropped. The caller's body is not changed.
   *
   * @param requestBody the original OpenAI-format request body
   * @param backend the backend to call
   * @param model the model to name in the request
   * @return the backend's raw JSON response
   * @throws RuntimeException if the backend returns a non-200 response or the call fails
   */
  public JsonNode forwardRawChat(JsonNode requestBody, BackendEntry backend, String model) {
    final ObjectNode body = ((ObjectNode) requestBody).deepCopy();
    body.put(MODEL, model);
    body.put("stream", false);
    body.remove(REASONING_EFFORT);
    return postRaw(body, backend, model, "apple", "Raw chat passthrough");
  }

  // One raw POST to /v1/chat/completions through the cloud gate, timed and logged.
  private JsonNode postRaw(
      ObjectNode body, BackendEntry backend, String model, String reason, String what) {
    log.info("ProxyService: {} → backend='{}'", what, backend.id());
    long t = System.currentTimeMillis();
    final String name = what + " to '" + backend.id() + "'";
    final String url = backend.url() + "/v1/chat/completions";
    final JsonNode response =
        CloudGate.because(
            reason,
            () ->
                guarded(
                    name,
                    url,
                    model,
                    body,
                    () ->
                        throughGate(
                            url,
                            model,
                            "vision".equals(reason) ? Priority.VISION : Priority.INTERACTIVE,
                            () ->
                                http.postJson(
                                    name, url, Map.of(), body, parseDuration(backend.timeout())))));
    log.info(
        "ProxyService: backend='{}' {} responded in {}ms",
        backend.id(),
        what,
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
