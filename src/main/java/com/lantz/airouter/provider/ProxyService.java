package com.lantz.airouter.provider;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lantz.airouter.registry.BackendConfig;
import com.lantz.airouter.registry.BackendType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * Forwards a prompt to a non-Ollama backend and returns the response text.
 *
 * <p>Handles {@link BackendType#OPENAI}, {@link BackendType#ANTHROPIC}, and
 * {@link BackendType#OLLAMA} backends using synchronous (non-streaming) HTTP calls;
 * the full response is buffered before returning.  Streaming passthrough is a future
 * enhancement.</p>
 *
 * <p>{@link BackendType#GEMINI} forwarding is not yet implemented.</p>
 *
 * <p>Called by {@code ClusterService.dispatchToBackend()} when the resolved backend
 * model is not the backend's primary model (i.e. direct forwarding is required
 * rather than routing through a LangChain4j specialist agent).</p>
 */
@Service
public class ProxyService {

    private static final Logger log = LoggerFactory.getLogger(ProxyService.class);

    private final HttpClient   http;
    private final ObjectMapper mapper = new ObjectMapper();

    /** Creates a {@code ProxyService} and initialises the shared HTTP client. */
    public ProxyService() {
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    /**
     * Forwards a plain-text prompt to the external backend and returns the
     * assistant's text response.
     *
     * @param prompt    the user prompt to send
     * @param backend   resolved backend configuration (type, url, apiKey)
     * @param modelName the exact model name to request from the backend
     * @param sessionId session identifier (not sent to external provider;
     *                  reserved for future memory integration)
     * @return the response text from the external backend
     * @throws RuntimeException if the backend returns a non-200 response or
     *                          the response cannot be parsed
     */
    public String forward(String prompt, BackendConfig backend, String modelName, String sessionId) {
        log.info("ProxyService: forwarding to backend='{}' model='{}' session={}",
                backend.id(), modelName, sessionId);
        long t = System.currentTimeMillis();

        String result = switch (backend.type()) {
            case OPENAI    -> forwardOpenAi(prompt, backend, modelName);
            case ANTHROPIC -> forwardAnthropic(prompt, backend, modelName);
            case GEMINI    -> throw new UnsupportedOperationException(
                    "Gemini backend proxy is not yet implemented; use type=openai with Google's " +
                    "OpenAI-compatible shim at generativelanguage.googleapis.com/v1beta/openai/");
            case OLLAMA    -> forwardOllama(prompt, backend, modelName);
        };

        log.info("ProxyService: backend='{}' responded in {}ms", backend.id(), System.currentTimeMillis() - t);
        return result;
    }

    // ── OpenAI-compatible (Groq, DeepSeek, Together AI, real OpenAI, …) ──────

    private String forwardOpenAi(String prompt, BackendConfig backend, String modelName) {
        try {
            String body = mapper.writeValueAsString(Map.of(
                    "model",    modelName,
                    "messages", List.of(Map.of("role", "user", "content", prompt))
            ));

            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(backend.url() + "/chat/completions"))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + backend.apiKey())
                    .timeout(parseDuration(backend.timeout()))
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();

            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) {
                throw new RuntimeException("HTTP " + resp.statusCode() + ": " +
                        resp.body().substring(0, Math.min(300, resp.body().length())));
            }

            return mapper.readTree(resp.body())
                    .path("choices").path(0)
                    .path("message").path("content")
                    .asText();

        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("OpenAI proxy to '" + backend.id() + "' failed: " + e.getMessage(), e);
        }
    }

    // ── Anthropic ─────────────────────────────────────────────────────────────

    private String forwardAnthropic(String prompt, BackendConfig backend, String modelName) {
        try {
            String body = mapper.writeValueAsString(Map.of(
                    "model",      modelName,
                    "max_tokens", 4096,
                    "messages",   List.of(Map.of("role", "user", "content", prompt))
            ));

            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(backend.url() + "/v1/messages"))
                    .header("Content-Type",    "application/json")
                    .header("x-api-key",       backend.apiKey())
                    .header("anthropic-version", "2023-06-01")
                    .timeout(parseDuration(backend.timeout()))
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();

            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) {
                throw new RuntimeException("HTTP " + resp.statusCode() + ": " +
                        resp.body().substring(0, Math.min(300, resp.body().length())));
            }

            // Anthropic response: {"content":[{"type":"text","text":"..."}],...}
            return mapper.readTree(resp.body())
                    .path("content").path(0)
                    .path("text")
                    .asText();

        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("Anthropic proxy to '" + backend.id() + "' failed: " + e.getMessage(), e);
        }
    }

    // ── Ollama ────────────────────────────────────────────────────────────────

    private String forwardOllama(String prompt, BackendConfig backend, String modelName) {
        try {
            String body = mapper.writeValueAsString(Map.of(
                    "model",    modelName,
                    "messages", List.of(Map.of("role", "user", "content", prompt)),
                    "stream",   false
            ));

            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(backend.url() + "/api/chat"))
                    .header("Content-Type", "application/json")
                    .timeout(parseDuration(backend.timeout()))
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();

            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) {
                throw new RuntimeException("HTTP " + resp.statusCode() + ": " +
                        resp.body().substring(0, Math.min(300, resp.body().length())));
            }

            return mapper.readTree(resp.body())
                    .path("message").path("content")
                    .asText();

        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("Ollama proxy to '" + backend.id() + "' failed: " + e.getMessage(), e);
        }
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private Duration parseDuration(String value) {
        if (value != null && value.endsWith("s")) {
            try {
                return Duration.ofSeconds(Long.parseLong(value.substring(0, value.length() - 1)));
            } catch (NumberFormatException ignored) {}
        }
        return Duration.ofSeconds(120);
    }
}
