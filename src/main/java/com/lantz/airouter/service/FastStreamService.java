package com.lantz.airouter.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lantz.airouter.config.LocalConfig;
import com.lantz.airouter.gate.NodeGate;
import com.lantz.airouter.gate.NodeGates;
import com.lantz.airouter.gate.Priority;
import com.lantz.protocol.backend.ChatTurn;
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
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * The live fast stream: a streaming {@code /api/chat} call straight to the fast Ollama node, each
 * token handed over as Ollama writes it. Answers what no agent needs to: the {@code fast} route on
 * a streaming request, and Claude Code's tool-result narration.
 *
 * <p>Called directly over HTTP (not through LangChain4j's {@code TokenStream}) so a client that
 * goes away stops generation: a failing token consumer closes the response body, which drops the
 * connection, and Ollama stops instead of running on to {@code num_predict} for nobody.
 *
 * <p>Request shape (unchanged from {@code ProtocolUtils.ollamaStream} in frontend-protocols 2.x):
 * the router's system message, then the most recent {@code ollama.stream.max-turns} turns of the
 * client's history and the prompt (dropping whole user/assistant pairs so the last message stays
 * the user's), {@code think: false} (no reasoning before the first visible token), {@code num_ctx}
 * from {@code ollama.stream.num-ctx} (must match the fast agents', or Ollama reloads the model) and
 * {@code num_predict} from {@code ollama.stream.num-predict} (2048). History that wouldn't leave
 * room for the answer in {@code num_ctx} loses its oldest pairs too, by an estimate of 4 characters
 * a token. The token count reported is Ollama's own {@code eval_count} from its final chunk
 * (Ai-router#21), or the number of chunks when it sends none.
 */
@Component
public class FastStreamService {

  private static final Logger log = LoggerFactory.getLogger(FastStreamService.class);

  private final LocalConfig localConfig;
  private final int maxTurns;
  private final int numCtx;
  private final int numPredict;
  private final ObjectMapper mapper = new ObjectMapper();

  /** One client for every stream: an HttpClient owns a selector thread and connection pool. */
  private final HttpClient httpClient =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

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

  /**
   * Creates the service.
   *
   * @param localConfig the fast node's URL, model, timeout and system message
   * @param maxTurns history messages kept ({@code ollama.stream.max-turns}, default 30)
   * @param numCtx Ollama context window ({@code ollama.stream.num-ctx}, default 32768)
   * @param numPredict answer length cap ({@code ollama.stream.num-predict}, default 2048)
   */
  public FastStreamService(
      final LocalConfig localConfig,
      @Value("${ollama.stream.max-turns:30}") final int maxTurns,
      @Value("${ollama.stream.num-ctx:32768}") final int numCtx,
      @Value("${ollama.stream.num-predict:2048}") final int numPredict) {
    this.localConfig = localConfig;
    this.maxTurns = maxTurns;
    this.numCtx = numCtx;
    this.numPredict = numPredict;
  }

  /**
   * Streams an answer from the fast node.
   *
   * @param history the client's earlier turns, oldest first
   * @param prompt the current user message
   * @param images base64 images attached to the current message
   * @param model the model to stream, or {@code null} for the fast node's default
   * @param onToken receives each non-empty token; an exception it throws stops the stream and
   *     propagates
   * @return the number of tokens received
   * @throws IllegalStateException if Ollama answers with an error status or the call fails
   */
  public int stream(
      final List<ChatTurn> history,
      final String prompt,
      final List<String> images,
      final String model,
      final Consumer<String> onToken) {
    final List<ChatTurn> turns = new ArrayList<>(history);
    turns.add(new ChatTurn("user", prompt, images));
    try {
      return send(trim(turns), model, onToken);
    } catch (IOException e) {
      throw new IllegalStateException("Fast stream failed: " + e.getMessage(), e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted while streaming the fast answer", e);
    }
  }

  /**
   * Keeps the most recent turns, dropping an even number so the last stays the user's: at most
   * {@code max-turns}, and no more than leave room for the system message and the answer in {@code
   * num_ctx}. The prompt itself is always kept.
   */
  List<ChatTurn> trim(final List<ChatTurn> turns) {
    int drop = Math.max(0, turns.size() - maxTurns);
    if (drop % 2 != 0) drop++;
    final int budget = numCtx - numPredict - estimateTokens(localConfig.getSystemMessage());
    while (drop + 2 < turns.size() && estimate(turns.subList(drop, turns.size())) > budget) {
      drop += 2;
    }
    return turns.subList(Math.min(drop, turns.size() - 1), turns.size());
  }

  private static int estimate(final List<ChatTurn> turns) {
    int total = 0;
    for (final ChatTurn t : turns) total += estimateTokens(t.text()) + 4;
    return total;
  }

  /** About 4 characters a token: the same estimate as chat memory's. */
  static int estimateTokens(final String text) {
    return text == null ? 0 : (text.length() + 3) / 4;
  }

  private int send(
      final List<ChatTurn> turns, final String modelOverride, final Consumer<String> onToken)
      throws IOException, InterruptedException {
    final String url = localConfig.getDefaultModelUrl();
    final String model =
        modelOverride != null && !modelOverride.isBlank()
            ? modelOverride
            : localConfig.getDefaultModelName();

    final ArrayNode messages = mapper.createArrayNode();
    messages.addObject().put("role", "system").put("content", localConfig.getSystemMessage());
    for (final ChatTurn turn : turns) {
      final ObjectNode msg =
          messages.addObject().put("role", turn.role()).put("content", turn.text());
      if (!turn.images().isEmpty()) {
        final ArrayNode imgs = msg.putArray("images");
        turn.images().forEach(imgs::add);
      }
    }
    log.info(
        "FastStream → {} model={} messages={} (history turns={})",
        url,
        model,
        messages.size(),
        turns.size());

    final ObjectNode body = mapper.createObjectNode();
    body.put("model", model);
    body.set("messages", messages);
    body.put("stream", true);
    // Never let a thinking-capable model (e.g. qwen3.5) spend the token budget on reasoning before
    // the first visible token. Ignored by models without thinking support.
    body.put("think", false);
    body.putObject("options").put("num_ctx", numCtx).put("num_predict", numPredict);

    final long start = System.currentTimeMillis();
    final HttpRequest request =
        HttpRequest.newBuilder()
            .uri(URI.create(url + "/api/chat"))
            .header("Content-Type", "application/json")
            .timeout(Duration.ofSeconds(timeoutSecs(localConfig.getDefaultModelTimeout())))
            .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)))
            .build();
    try (NodeGate.Permit ignored = gates.acquire(url, model, Priority.INTERACTIVE)) {
      final HttpResponse<InputStream> response =
          httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());

      int tokenCount = 0;
      int evalCount = -1;
      int promptCount = -1;
      // Closing the body (try-with-resources) drops the connection, which makes Ollama stop
      // generating — so a consumer failure (the client went away) ends the stream right here.
      try (BufferedReader reader =
          new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
        if (response.statusCode() != 200) {
          throw new IllegalStateException("Ollama returned HTTP " + response.statusCode());
        }
        String line;
        while ((line = reader.readLine()) != null) {
          if (line.isBlank()) continue;
          final JsonNode chunk;
          try {
            chunk = mapper.readTree(line);
          } catch (IOException e) {
            log.warn("FastStream: failed to parse chunk: {}", e.getMessage());
            continue;
          }
          if (chunk.has("error")) {
            throw new IllegalStateException("Ollama error: " + chunk.path("error").asText());
          }
          final String text = chunk.path("message").path("content").asText("");
          if (chunk.path("done").asBoolean(false)) {
            evalCount = chunk.path("eval_count").asInt(-1);
            promptCount = chunk.path("prompt_eval_count").asInt(-1);
          } else if (!text.isEmpty()) {
            tokenCount++;
            onToken.accept(text);
          }
        }
      }
      final int tokens = evalCount >= 0 ? evalCount : tokenCount;
      log.info(
          "FastStream ← {} tokens ({}), prompt {} tokens, in {}ms",
          tokens,
          evalCount >= 0 ? "eval_count" : "chunks",
          promptCount >= 0 ? promptCount : "?",
          System.currentTimeMillis() - start);
      return tokens;
    }
  }

  /** Parses a {@code "180s"} timeout; anything else is 180 seconds. */
  static long timeoutSecs(final String value) {
    if (value != null && value.endsWith("s")) {
      try {
        return Long.parseLong(value.substring(0, value.length() - 1));
      } catch (NumberFormatException ignored) {
        // fall through to the default
      }
    }
    return 180;
  }
}
