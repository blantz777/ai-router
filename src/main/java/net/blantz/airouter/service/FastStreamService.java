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
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import net.blantz.airouter.config.LocalConfig;
import net.blantz.airouter.gate.NodeGate;
import net.blantz.airouter.gate.NodeGates;
import net.blantz.airouter.gate.Priority;
import net.blantz.protocol.backend.ChatTurn;
import org.jspecify.annotations.Nullable;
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

  /** The rolling summary of lost turns; none until Spring sets it (or when it is off). */
  private net.blantz.airouter.memory.ConversationSummaries summaries;

  /**
   * Adds the session's rolling summary to the system message and folds the turns {@link #trim}
   * leaves out into it.
   *
   * @param summaries the summaries
   */
  @Autowired(required = false)
  void setSummaries(final net.blantz.airouter.memory.ConversationSummaries summaries) {
    this.summaries = summaries;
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
   * @param sid the session: its rolling summary joins the system message, and the turns left out
   *     are folded into it ({@code null} for neither)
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
      final String sid,
      final List<ChatTurn> history,
      final String prompt,
      final List<String> images,
      final @Nullable String model,
      final Consumer<String> onToken) {
    final List<ChatTurn> turns = new ArrayList<>(history);
    turns.add(new ChatTurn("user", prompt, images));
    final String system =
        summaries == null
            ? localConfig.getSystemMessage()
            : summaries.withSummary(localConfig.getSystemMessage(), sid);
    final List<ChatTurn> kept = trim(turns, system);
    if (summaries != null && kept.size() < turns.size()) {
      summaries.fold(sid, messages(turns.subList(0, turns.size() - kept.size())));
    }
    final Target target =
        new Target(
            localConfig.getDefaultModelUrl(),
            model != null && !model.isBlank() ? model : localConfig.getDefaultModelName(),
            numCtx,
            localConfig.getDefaultModelTimeout(),
            false);
    return send(target, kept, system, onToken);
  }

  /**
   * Where a stream goes: an Ollama node's base URL and model, its {@code num_ctx} ({@code null}:
   * Ollama's, as the non-streamed proxy sends), the timeout ({@code "180s"}) and {@code think}
   * ({@code null}: not sent).
   *
   * @param url the node's base URL
   * @param model the model
   * @param numCtx the context window, or {@code null}
   * @param timeout the request timeout
   * @param think whether the model may reason first, or {@code null} to leave it
   */
  public record Target(
      String url,
      @Nullable String model,
      @Nullable Integer numCtx,
      String timeout,
      @Nullable Boolean think) {}

  /**
   * Streams an answer from any Ollama node (Ai-router#20: a registry model asked for by name, which
   * used to arrive in one piece): the router's system message and the client's history, as on the
   * fast node, in the node's gate.
   *
   * @param target the node and model
   * @param sid the session (its summary joins the system message), or {@code null}
   * @param history the client's earlier turns, oldest first
   * @param prompt the current user message
   * @param images base64 images attached to the current message
   * @param onToken receives each non-empty token
   * @return the number of tokens received
   * @throws IllegalStateException if Ollama answers with an error status or the call fails
   */
  public int streamFrom(
      final Target target,
      final String sid,
      final List<ChatTurn> history,
      final String prompt,
      final List<String> images,
      final Consumer<String> onToken) {
    final List<ChatTurn> turns = new ArrayList<>(history);
    turns.add(new ChatTurn("user", prompt, images));
    final String system =
        summaries == null
            ? localConfig.getSystemMessage()
            : summaries.withSummary(localConfig.getSystemMessage(), sid);
    return send(target, trim(turns, system), system, onToken);
  }

  private int send(
      final Target target,
      final List<ChatTurn> turns,
      final String system,
      final Consumer<String> onToken) {
    try {
      return sendTo(target, turns, system, onToken);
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
    return trim(turns, localConfig.getSystemMessage());
  }

  private List<ChatTurn> trim(final List<ChatTurn> turns, final String system) {
    int drop = Math.max(0, turns.size() - maxTurns);
    if (drop % 2 != 0) drop++;
    final int budget = numCtx - numPredict - estimateTokens(system);
    while (drop + 2 < turns.size() && estimate(turns.subList(drop, turns.size())) > budget) {
      drop += 2;
    }
    return turns.subList(Math.min(drop, turns.size() - 1), turns.size());
  }

  /** User and assistant turns as chat messages, for the summary. */
  private static List<dev.langchain4j.data.message.ChatMessage> messages(
      final List<ChatTurn> turns) {
    final List<dev.langchain4j.data.message.ChatMessage> out = new ArrayList<>(turns.size());
    for (final ChatTurn t : turns) {
      if ("assistant".equals(t.role())) {
        out.add(dev.langchain4j.data.message.AiMessage.from(t.text()));
      } else if ("user".equals(t.role()) && t.text() != null && !t.text().isBlank()) {
        out.add(dev.langchain4j.data.message.UserMessage.from(t.text()));
      }
    }
    return out;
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

  private int sendTo(
      final Target target,
      final List<ChatTurn> turns,
      final String system,
      final Consumer<String> onToken)
      throws IOException, InterruptedException {
    final String url = target.url();
    final String model = target.model();

    final ArrayNode messages = mapper.createArrayNode();
    messages.addObject().put("role", "system").put("content", system);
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
    // The fast stream never lets a thinking-capable model (e.g. qwen3.5) spend the token budget on
    // reasoning before the first visible token; a registry model keeps its own default.
    if (target.think() != null) body.put("think", target.think());
    final ObjectNode options = body.putObject("options").put("num_predict", numPredict);
    if (target.numCtx() != null) options.put("num_ctx", target.numCtx());

    final long start = System.currentTimeMillis();
    final HttpRequest request =
        HttpRequest.newBuilder()
            .uri(URI.create(url + "/api/chat"))
            .header("Content-Type", "application/json")
            .timeout(Duration.ofSeconds(timeoutSecs(target.timeout())))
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
