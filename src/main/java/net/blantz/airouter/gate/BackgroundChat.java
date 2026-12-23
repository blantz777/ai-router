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
package net.blantz.airouter.gate;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import net.blantz.airouter.config.LocalConfig;
import org.jspecify.annotations.Nullable;

/**
 * One non-streamed call to a model (the fast one unless told otherwise) at {@link
 * Priority#BACKGROUND} in the fast node's gate, for work no request waits on: the rolling
 * conversation summary (Ai-router#21) and the jobs' model calls (cluster-build#11). Thinking off,
 * {@code num_ctx} the fast stream's (so the model isn't reloaded).
 */
public final class BackgroundChat {

  private final java.util.function.Supplier<String> url;
  private final java.util.function.Supplier<String> model;
  private final int numCtx;
  private final long timeoutMs;
  private final ObjectMapper mapper = new ObjectMapper();
  private final HttpClient http =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
  private volatile NodeGates gates = NodeGates.ungated();

  /**
   * Creates the client.
   *
   * @param localConfig the fast node's URL, model and timeout
   * @param numCtx the context to send ({@code ollama.stream.num-ctx})
   */
  public BackgroundChat(final LocalConfig localConfig, final int numCtx) {
    this.url = localConfig::getDefaultModelUrl;
    this.model = localConfig::getDefaultModelName;
    this.numCtx = numCtx;
    this.timeoutMs = Math.max(60_000L, localConfig.getDefaultModelTimeoutMs());
  }

  /**
   * Creates a client for another node and model (the briefing's classifier on brainiac).
   *
   * @param url the node's Ollama URL
   * @param model the model
   * @param numCtx the context to send (the backend's own, so the model isn't reloaded)
   * @param timeout the per-call timeout
   */
  public BackgroundChat(
      final String url, final String model, final int numCtx, final Duration timeout) {
    this.url = () -> url;
    this.model = () -> model;
    this.numCtx = numCtx;
    this.timeoutMs = timeout.toMillis();
  }

  /**
   * Makes each call wait for a slot on the fast node.
   *
   * @param gates the gates
   */
  public void setNodeGates(final NodeGates gates) {
    this.gates = gates;
  }

  /**
   * An answer and Ollama's token counts.
   *
   * @param text the answer text, {@code ""} when empty
   * @param inputTokens {@code prompt_eval_count}, or {@code null}
   * @param outputTokens {@code eval_count}, or {@code null}
   */
  public record Reply(String text, @Nullable Integer inputTokens, @Nullable Integer outputTokens) {}

  /**
   * Asks the model, at {@code background} priority.
   *
   * @param system the system message
   * @param user the user message
   * @param numPredict the answer's token cap
   * @return the answer text, {@code ""} when it is empty
   * @throws IOException if the call fails or Ollama answers with an error status
   * @throws InterruptedException if interrupted while waiting or calling
   */
  public String chat(final String system, final String user, final int numPredict)
      throws IOException, InterruptedException {
    final ArrayNode messages = mapper.createArrayNode();
    messages.addObject().put("role", "system").put("content", system);
    messages.addObject().put("role", "user").put("content", user);
    return call(messages, null, numPredict, Priority.BACKGROUND).text();
  }

  /**
   * A system and a user message in, the answer's text out, at the given priority and a fixed
   * temperature: for a short, deterministic job a request waits on (the search rewrite).
   *
   * @param system the system message
   * @param user the user message
   * @param numPredict the answer's token cap
   * @param priority the place in the node's line
   * @param temperature the sampling temperature ({@code 0}: the same answer every time)
   * @return the answer text, {@code ""} when it is empty
   * @throws IOException if the call fails or Ollama answers with an error status
   * @throws InterruptedException if interrupted while waiting or calling
   */
  public String ask(
      final String system,
      final String user,
      final int numPredict,
      final Priority priority,
      final double temperature)
      throws IOException, InterruptedException {
    final ArrayNode messages = mapper.createArrayNode();
    messages.addObject().put("role", "system").put("content", system);
    messages.addObject().put("role", "user").put("content", user);
    return call(messages, null, numPredict, priority, temperature).text();
  }

  /**
   * One {@code /api/chat} call, not streamed, thinking off.
   *
   * @param messages the messages ({@code role}, {@code content})
   * @param format Ollama's {@code format} (a JSON schema, or {@code "json"}), or {@code null}
   * @param numPredict the answer's token cap
   * @param priority the place in the node's line
   * @return the answer and its token counts
   * @throws IOException if the call fails or Ollama answers with an error status
   * @throws InterruptedException if interrupted while waiting or calling
   */
  public Reply call(
      final ArrayNode messages,
      final @Nullable JsonNode format,
      final int numPredict,
      final Priority priority)
      throws IOException, InterruptedException {
    return call(messages, format, numPredict, priority, null);
  }

  private Reply call(
      final ArrayNode messages,
      final @Nullable JsonNode format,
      final int numPredict,
      final Priority priority,
      final @Nullable Double temperature)
      throws IOException, InterruptedException {
    final String url = this.url.get();
    final String model = this.model.get();
    final ObjectNode body = mapper.createObjectNode().put("model", model).put("stream", false);
    body.put("think", false);
    body.set("messages", messages);
    if (format != null) body.set("format", format);
    final ObjectNode options =
        body.putObject("options").put("num_ctx", numCtx).put("num_predict", numPredict);
    if (temperature != null) options.put("temperature", temperature);
    final HttpRequest request =
        HttpRequest.newBuilder()
            .uri(URI.create(url + "/api/chat"))
            .header("Content-Type", "application/json")
            .timeout(Duration.ofMillis(timeoutMs))
            .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)))
            .build();
    try (NodeGate.Permit ignored = gates.acquire(url, model, priority)) {
      final HttpResponse<String> response =
          http.send(request, HttpResponse.BodyHandlers.ofString());
      if (response.statusCode() != 200) {
        throw new IOException("Ollama returned HTTP " + response.statusCode());
      }
      final JsonNode reply = mapper.readTree(response.body());
      return new Reply(
          reply.path("message").path("content").asText(""),
          reply.has("prompt_eval_count") ? reply.get("prompt_eval_count").asInt() : null,
          reply.has("eval_count") ? reply.get("eval_count").asInt() : null);
    }
  }
}
