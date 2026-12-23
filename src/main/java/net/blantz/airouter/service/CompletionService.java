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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import net.blantz.airouter.gate.NodeGate;
import net.blantz.airouter.gate.NodeGates;
import net.blantz.airouter.gate.Priority;
import net.blantz.protocol.backend.ChatEvent;
import net.blantz.protocol.backend.ChatSink;
import net.blantz.protocol.backend.CompletionBackend;
import net.blantz.protocol.backend.CompletionRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.stereotype.Component;

/**
 * Code autocomplete: fill-in-the-middle on a fast coder model, for {@code POST /v1/completions} and
 * Ollama {@code /api/generate} with a {@code suffix}.
 *
 * <p>Every completion runs on one configured model ({@code cluster.completion.model}, on {@code
 * cluster.completion.url}) whatever model the client names: an editor's autocomplete wants the
 * fastest good FIM model, not the chat model it was configured with. The prompt is built from
 * {@code cluster.completion.fim-template} ({@code {prefix}}/{@code {suffix}} placeholders, Qwen's
 * FIM tokens by default) and sent with {@code raw: true}, so the model's chat template never wraps
 * it — this works for models whose Ollama template has no FIM support. A client that formats its
 * own FIM prompt sends {@code raw: true} and its prompt goes as is. The model stays loaded for
 * {@code cluster.completion.keep-alive}, and a client that cancels (editors cancel on every
 * keystroke) closes the stream, which stops Ollama.
 */
@Component
@ConditionalOnBooleanProperty(name = "cluster.completion.enabled", matchIfMissing = true)
public class CompletionService implements CompletionBackend {

  private static final Logger log = LoggerFactory.getLogger(CompletionService.class);

  /** Settings for the completion model. */
  record Settings(
      String url,
      String model,
      int numCtx,
      String keepAlive,
      int maxTokens,
      double temperature,
      String fimTemplate,
      List<String> stop,
      long timeoutSecs) {}

  private final Settings settings;
  private final HttpClient http;

  /** The gates every Ollama call waits in; none until Spring sets them. */
  private NodeGates gates = NodeGates.ungated();

  /**
   * Makes each call wait for a slot on its node.
   *
   * @param gates the gates
   */
  @Autowired(required = false)
  void setNodeGates(final NodeGates gates) {
    this.gates = gates;
  }

  private final ObjectMapper mapper = new ObjectMapper();

  /**
   * Creates the service.
   *
   * @param url the Ollama host ({@code cluster.completion.url})
   * @param model the FIM model ({@code cluster.completion.model})
   * @param numCtx its context window ({@code cluster.completion.num-ctx})
   * @param keepAlive how long Ollama keeps it loaded ({@code cluster.completion.keep-alive})
   * @param maxTokens tokens per completion when the client sets none ({@code
   *     cluster.completion.max-tokens})
   * @param temperature temperature when the client sets none ({@code
   *     cluster.completion.temperature})
   * @param fimTemplate the FIM prompt ({@code cluster.completion.fim-template})
   * @param stop the model's end-of-completion tokens ({@code cluster.completion.stop})
   * @param timeout the call timeout, e.g. {@code 60s} ({@code cluster.completion.timeout})
   */
  @Autowired
  public CompletionService(
      @Value("${cluster.completion.url}") final String url,
      @Value("${cluster.completion.model}") final String model,
      @Value("${cluster.completion.num-ctx:8192}") final int numCtx,
      @Value("${cluster.completion.keep-alive:30m}") final String keepAlive,
      @Value("${cluster.completion.max-tokens:128}") final int maxTokens,
      @Value("${cluster.completion.temperature:0.2}") final double temperature,
      @Value("${cluster.completion.fim-template}") final String fimTemplate,
      @Value("${cluster.completion.stop}") final List<String> stop,
      @Value("${cluster.completion.timeout:60s}") final String timeout) {
    this(
        new Settings(
            url,
            model,
            numCtx,
            keepAlive,
            maxTokens,
            temperature,
            fimTemplate,
            stop,
            FastStreamService.timeoutSecs(timeout)),
        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build());
  }

  CompletionService(final Settings settings, final HttpClient http) {
    this.settings = settings;
    this.http = http;
  }

  @Override
  public void complete(final CompletionRequest request, final ChatSink sink) {
    try {
      send(body(request), sink);
    } catch (IOException e) {
      throw new IllegalStateException("Completion model call failed: " + e.getMessage(), e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted while calling the completion model", e);
    }
  }

  /**
   * The prompt sent to the model: the client's own when {@code raw}, else the FIM template filled
   * with the prefix and the suffix ({@code ""} for a plain continuation).
   *
   * @param request the request
   * @return the prompt
   */
  String prompt(final CompletionRequest request) {
    if (request.raw()) return request.prompt();
    final String suffix = request.suffix() == null ? "" : request.suffix();
    // Fill {suffix} first: a prefix containing the text "{suffix}" must not be expanded.
    final int at = settings.fimTemplate().indexOf("{prefix}");
    final String before = settings.fimTemplate().substring(0, at).replace("{suffix}", suffix);
    final String after =
        settings.fimTemplate().substring(at + "{prefix}".length()).replace("{suffix}", suffix);
    return before + request.prompt() + after;
  }

  /** The Ollama {@code /api/generate} body. */
  ObjectNode body(final CompletionRequest request) {
    final ObjectNode body =
        mapper
            .createObjectNode()
            .put("model", settings.model())
            .put("prompt", prompt(request))
            .put("raw", true)
            .put("stream", true)
            .put("keep_alive", settings.keepAlive());
    final ObjectNode options =
        body.putObject("options")
            .put("num_ctx", settings.numCtx())
            .put(
                "num_predict",
                request.maxTokens() != null ? request.maxTokens() : settings.maxTokens())
            .put(
                "temperature",
                request.temperature() != null ? request.temperature() : settings.temperature());
    final Set<String> stop = new LinkedHashSet<>(settings.stop());
    stop.addAll(request.stop());
    final ArrayNode stops = options.putArray("stop");
    stop.forEach(stops::add);
    return body;
  }

  private void send(final ObjectNode body, final ChatSink sink)
      throws IOException, InterruptedException {
    final long start = System.currentTimeMillis();
    final HttpRequest request =
        HttpRequest.newBuilder()
            .uri(URI.create(settings.url() + "/api/generate"))
            .header("Content-Type", "application/json")
            .timeout(Duration.ofSeconds(settings.timeoutSecs()))
            .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)))
            .build();
    try (NodeGate.Permit ignored =
        gates.acquire(settings.url(), settings.model(), Priority.BACKGROUND)) {
      final HttpResponse<InputStream> response =
          http.send(request, HttpResponse.BodyHandlers.ofInputStream());
      Integer outputTokens = null;
      // Closing the body drops the connection, so Ollama stops when the editor cancels.
      try (BufferedReader reader =
          new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
        if (response.statusCode() != 200) {
          throw new IllegalStateException(error(reader.readLine(), response.statusCode()));
        }
        String line;
        while ((line = reader.readLine()) != null) {
          if (line.isBlank()) continue;
          final JsonNode chunk = mapper.readTree(line);
          if (chunk.has("error")) throw new IllegalStateException(error(line, 200));
          final String text = chunk.path("response").asText("");
          if (!text.isEmpty()) sink.text(text);
          if (chunk.path("done").asBoolean(false) && chunk.has("eval_count")) {
            outputTokens = chunk.get("eval_count").asInt();
          }
        }
      }
      log.debug(
          "Completion ← {} tokens in {}ms ({})",
          outputTokens,
          System.currentTimeMillis() - start,
          settings.model());
      sink.accept(new ChatEvent.Done(outputTokens));
    }
  }

  private String error(final String line, final int status) {
    String detail = "HTTP " + status;
    if (line != null && !line.isBlank()) {
      try {
        detail = mapper.readTree(line).path("error").asText(detail);
      } catch (IOException e) {
        detail = line;
      }
    }
    return "Completion model " + settings.model() + " failed: " + detail;
  }
}
