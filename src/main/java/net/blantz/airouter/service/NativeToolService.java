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
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.blantz.airouter.gate.NodeGate;
import net.blantz.airouter.gate.NodeGates;
import net.blantz.airouter.gate.Priority;
import net.blantz.airouter.registry.BackendEntry;
import net.blantz.airouter.registry.BackendRegistry;
import net.blantz.airouter.registry.BackendType;
import net.blantz.protocol.backend.ChatEvent;
import net.blantz.protocol.backend.ChatRequest;
import net.blantz.protocol.backend.ChatSink;
import net.blantz.protocol.backend.Message;
import net.blantz.protocol.backend.PromptTooLongException;
import net.blantz.protocol.backend.ToolCall;
import net.blantz.protocol.backend.ToolSpec;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Native tool calling: a request whose client offers its own tools (Claude Code, Continue.dev,
 * OpenHands, an OpenAI or Ollama agent) goes straight to a tool-capable Ollama model with those
 * tools and the client's full conversation, and the model's {@code tool_calls} go back to the
 * client to run. The router adds nothing of its own on this path: no routing, no memory, no keyword
 * tools, no system message. The client owns the agent loop; the router picks the model and
 * translates the wire format.
 *
 * <p>The model is the backend for {@code cluster.tools.native.role} (default {@code code}), unless
 * the client names one: a role alias ({@code coder}, {@code planner}, {@code brainiac}, …) picks
 * that role's backend, and a model an Ollama backend serves is used as named. The call sends that
 * backend's {@code num_ctx} (so Ollama doesn't reload the model) and {@code truncate: false}: a
 * conversation longer than the context window fails with an error naming the window, instead of
 * Ollama silently dropping its start (the system prompt and the tool definitions).
 */
@Component
public class NativeToolService {

  private static final Logger log = LoggerFactory.getLogger(NativeToolService.class);
  private static final int DEFAULT_NUM_CTX = 32_768;

  /** Ollama's refusal of a prompt longer than the window, with both sizes. */
  private static final Pattern TOO_LONG =
      Pattern.compile("\\((\\d+) tokens\\) exceeds the available context size \\((\\d+) tokens\\)");

  /** Client model names that pick a role's backend. */
  private static final Map<String, String> ROLE_ALIASES =
      Map.ofEntries(
          Map.entry("code", "code"),
          Map.entry("coder", "code"),
          Map.entry("plan", "plan"),
          Map.entry("planner", "plan"),
          Map.entry("brainiac", "brainiac"),
          Map.entry("fast", "fast"),
          Map.entry("vision", "vision"),
          Map.entry("review", "review"),
          Map.entry("critic", "review"));

  private final BackendRegistry registry;
  private final boolean enabled;
  private final String defaultRole;
  private final boolean think;
  private final int numPredict;
  private final HttpClient http;
  private String completionModel = "";
  private int completionNumCtx;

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
   * @param registry the backends
   * @param enabled whether native tool calling is on ({@code cluster.tools.native.enabled})
   * @param defaultRole the role whose model answers when the client names none we know ({@code
   *     cluster.tools.native.role})
   * @param think whether to let a thinking model reason first ({@code cluster.tools.native.think})
   * @param numPredict the most tokens one answer may generate ({@code
   *     cluster.tools.native.num-predict})
   */
  @Autowired
  public NativeToolService(
      final BackendRegistry registry,
      @Value("${cluster.tools.native.enabled:true}") final boolean enabled,
      @Value("${cluster.tools.native.role:code}") final String defaultRole,
      @Value("${cluster.tools.native.think:false}") final boolean think,
      @Value("${cluster.tools.native.num-predict:8192}") final int numPredict) {
    this(
        registry,
        enabled,
        defaultRole,
        think,
        numPredict,
        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build());
  }

  NativeToolService(
      final BackendRegistry registry,
      final boolean enabled,
      final String defaultRole,
      final boolean think,
      final int numPredict,
      final HttpClient http) {
    this.registry = registry;
    this.enabled = enabled;
    this.defaultRole = defaultRole;
    this.think = think;
    this.numPredict = numPredict;
    this.http = http;
  }

  /**
   * Whether this request takes the native path: the feature is on, the client offers tools, and it
   * is not a side request (Claude Code's structured-output title generation, the Gemini scorer).
   *
   * @param request the request
   * @return {@code true} to call {@link #answer}
   */
  public boolean handles(final ChatRequest request) {
    return enabled
        && request.hasClientTools()
        && !request.has(ChatRequest.Flag.STRUCTURED_OUTPUT)
        && !request.has(ChatRequest.Flag.AUXILIARY);
  }

  /**
   * Answers with the model: its text as it streams, then either its tool calls ({@link
   * ChatEvent.ToolCalls}) or {@link ChatEvent.Done}.
   *
   * @param request a request {@link #handles} accepts
   * @param sink receives the answer
   * @throws IllegalStateException when no backend can answer or the call fails
   */
  public void answer(final ChatRequest request, final ChatSink sink) {
    final Target target = target(request.model());
    final ObjectNode body = body(request, target);
    log.info(
        "NativeTools → {} model={} messages={} tools={} num_ctx={}",
        target.backend().url(),
        target.model(),
        request.messages().size(),
        request.tools().size(),
        target.numCtx());
    try {
      send(body, target, sink);
    } catch (IOException e) {
      throw new IllegalStateException("Tool-calling model call failed: " + e.getMessage(), e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted while calling the tool-calling model", e);
    }
  }

  /** The backend, model and context window one request runs on. */
  record Target(BackendEntry backend, String model, int numCtx) {}

  /**
   * Picks the model: a role alias, else a model an Ollama backend serves, else the default role.
   *
   * @param requested the client's model name, or {@code null}
   * @return the target
   * @throws IllegalStateException when no healthy backend has the role
   */
  Target target(final @Nullable String requested) {
    final String name = requested == null ? "" : requested.toLowerCase(Locale.ROOT);
    final String aliasRole = ROLE_ALIASES.get(name);
    if (aliasRole == null && !name.isBlank()) {
      final String model = Objects.requireNonNull(requested, "a name");
      final Optional<BackendEntry> serving =
          registry.resolve(model).stream().filter(b -> b.type() == BackendType.OLLAMA).findFirst();
      if (serving.isPresent()) {
        final BackendEntry backend = serving.get();
        return new Target(backend, model, numCtxOf(model, backend));
      }
    }
    final String role = aliasRole != null ? aliasRole : defaultRole;
    final BackendEntry backend =
        registry
            .findByRole(role)
            .filter(b -> b.type() == BackendType.OLLAMA)
            .orElseThrow(
                () ->
                    new IllegalStateException(
                        "No healthy Ollama backend for role '" + role + "' to run tool calls"));
    return new Target(backend, backend.defaultModel(), numCtx(backend));
  }

  /**
   * The context a model is loaded with, so a tool call doesn't make Ollama reload it (Ai-router#8:
   * a client naming {@code qwen3-coder} got 32k while autocomplete loads it at 8192): the serving
   * backend's when it is that backend's model, else that of the backend whose model it is, else the
   * completion model's, else {@link #DEFAULT_NUM_CTX}.
   *
   * @param model the model the client named
   * @param serving the backend that serves it
   * @return its {@code num_ctx}
   */
  int numCtxOf(final String model, final BackendEntry serving) {
    final String name = withoutLatest(model);
    if (name.equals(withoutLatest(serving.defaultModel()))) {
      return numCtx(serving);
    }
    final Optional<Integer> configured =
        registry.allBackends().stream()
            .filter(b -> b.numCtx() > 0 && name.equals(withoutLatest(b.defaultModel())))
            .map(BackendEntry::numCtx)
            .findFirst();
    if (configured.isPresent()) {
      return configured.get();
    }
    if (completionNumCtx > 0 && name.equals(withoutLatest(completionModel))) {
      return completionNumCtx;
    }
    return DEFAULT_NUM_CTX;
  }

  /**
   * The autocomplete model and the context it is loaded with ({@code cluster.completion.*}), so a
   * client naming it for a tool call sends the same.
   *
   * @param model the completion model, or blank
   * @param numCtx its {@code num_ctx}, or 0
   */
  @org.springframework.beans.factory.annotation.Autowired
  void setCompletionModel(
      @Value("${cluster.completion.model:}") final String model,
      @Value("${cluster.completion.num-ctx:0}") final int numCtx) {
    this.completionModel = model == null ? "" : model;
    this.completionNumCtx = numCtx;
  }

  // Ollama's tag for a model with none: "qwen3-coder" and "qwen3-coder:latest" are one model.
  private static String withoutLatest(final String model) {
    final String name = model == null ? "" : model.toLowerCase(Locale.ROOT);
    return name.endsWith(":latest") ? name.substring(0, name.length() - ":latest".length()) : name;
  }

  private static int numCtx(final BackendEntry backend) {
    return backend.numCtx() > 0 ? backend.numCtx() : DEFAULT_NUM_CTX;
  }

  /** The Ollama {@code /api/chat} body: the conversation, the tools, and the model's options. */
  ObjectNode body(final ChatRequest request, final Target target) {
    final ObjectNode body = mapper.createObjectNode().put("model", target.model());
    final ArrayNode messages = body.putArray("messages");
    for (final Message message : request.messages()) messages.add(message(message));
    final ArrayNode tools = body.putArray("tools");
    for (final ToolSpec tool : request.tools()) {
      final ObjectNode fn =
          tools
              .addObject()
              .put("type", "function")
              .putObject("function")
              .put("name", tool.name())
              .put("description", tool.description());
      fn.set("parameters", tool.inputSchema());
    }
    body.put("stream", true);
    final String effort = net.blantz.airouter.effort.ReasoningEffort.current();
    if (effort != null && net.blantz.airouter.effort.ReasoningEffort.takesLevels(target.model())) {
      // Ai-router#5: gpt-oss takes the client's effort as think (it can't turn reasoning off).
      body.put("think", effort);
    } else {
      body.put("think", think);
    }
    body.put("truncate", false);
    body.putObject("options").put("num_ctx", target.numCtx()).put("num_predict", numPredict);
    return body;
  }

  private ObjectNode message(final Message message) {
    final ObjectNode out =
        mapper
            .createObjectNode()
            .put("role", message.role().name().toLowerCase(Locale.ROOT))
            .put("content", message.text());
    if (!message.images().isEmpty()) {
      final ArrayNode images = out.putArray("images");
      message.images().forEach(images::add);
    }
    if (!message.toolCalls().isEmpty()) {
      final ArrayNode calls = out.putArray("tool_calls");
      for (final ToolCall call : message.toolCalls()) {
        final ObjectNode fn = calls.addObject().putObject("function").put("name", call.name());
        fn.set("arguments", call.arguments());
      }
    }
    if (message.toolName() != null) out.put("tool_name", message.toolName());
    return out;
  }

  private void send(final ObjectNode body, final Target target, final ChatSink sink)
      throws IOException, InterruptedException {
    final long start = System.currentTimeMillis();
    final HttpRequest request =
        HttpRequest.newBuilder()
            .uri(URI.create(target.backend().url() + "/api/chat"))
            .header("Content-Type", "application/json")
            .timeout(Duration.ofSeconds(FastStreamService.timeoutSecs(target.backend().timeout())))
            .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)))
            .build();
    try (NodeGate.Permit ignored =
        gates.acquire(target.backend().url(), target.model(), Priority.INTERACTIVE)) {
      final HttpResponse<InputStream> response =
          http.send(request, HttpResponse.BodyHandlers.ofInputStream());

      final List<ToolCall> calls = new ArrayList<>();
      Integer outputTokens = null;
      int promptTokens = 0;
      // Closing the body drops the connection, so Ollama stops when the client goes away.
      try (BufferedReader reader =
          new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
        if (response.statusCode() != 200) {
          throw failure(reader.readLine(), response.statusCode(), target);
        }
        String line;
        while ((line = reader.readLine()) != null) {
          if (line.isBlank()) continue;
          final JsonNode chunk = mapper.readTree(line);
          if (chunk.has("error")) {
            throw failure(line, 200, target);
          }
          final JsonNode message = chunk.path("message");
          final String text = message.path("content").asText("");
          if (!text.isEmpty()) sink.text(text);
          for (final JsonNode call : message.path("tool_calls")) {
            final JsonNode fn = call.path("function");
            final JsonNode args = fn.get("arguments");
            calls.add(
                new ToolCall(
                    call.path("id").asText(null),
                    fn.path("name").asText(),
                    args != null && args.isObject() ? args : mapper.createObjectNode()));
          }
          if (chunk.path("done").asBoolean(false)) {
            if (chunk.has("eval_count")) outputTokens = chunk.get("eval_count").asInt();
            promptTokens = chunk.path("prompt_eval_count").asInt(0);
          }
        }
      }
      log.info(
          "NativeTools ← {} tool call(s) {} prompt={} output={} tokens in {}ms",
          calls.size(),
          calls.stream().map(ToolCall::name).toList(),
          promptTokens,
          outputTokens,
          System.currentTimeMillis() - start);
      if (promptTokens > target.numCtx()) {
        // Ollama's own engine (gpt-oss, qwen3.5) runs an over-long prompt instead of refusing it.
        log.warn(
            "NativeTools: prompt of {} tokens is over {}'s window (num_ctx {})",
            promptTokens,
            target.model(),
            target.numCtx());
      }
      // The prompt's real size goes back to the client (Anthropic usage.input_tokens), so Claude
      // Code knows how full the window is and compacts in time.
      final Integer inputTokens = promptTokens > 0 ? promptTokens : null;
      if (calls.isEmpty()) sink.accept(new ChatEvent.Done(outputTokens, inputTokens));
      else sink.accept(new ChatEvent.ToolCalls(calls, outputTokens, inputTokens));
    }
  }

  /**
   * Ollama's error as an exception: {@link PromptTooLongException} when it gives the prompt's size
   * and the window ({@code request (54508 tokens) exceeds the available context size (32768
   * tokens)}, the llama.cpp engine's refusal), which the client sees as Anthropic's "prompt is too
   * long" and compacts on; otherwise an {@link IllegalStateException}.
   */
  private RuntimeException failure(final String line, final int status, final Target target) {
    final String message = errorMessage(line, status, target);
    final Matcher m = TOO_LONG.matcher(message);
    if (m.find()) {
      return new PromptTooLongException(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)));
    }
    return new IllegalStateException(message);
  }

  /** Ollama's error, with the context window named when the conversation didn't fit. */
  private String errorMessage(final String line, final int status, final Target target) {
    String detail = "HTTP " + status;
    if (line != null && !line.isBlank()) {
      try {
        detail = mapper.readTree(line).path("error").asText(detail);
      } catch (IOException e) {
        detail = line;
      }
    }
    final String lower = detail.toLowerCase(Locale.ROOT);
    if (lower.contains("context") || lower.contains("too long") || lower.contains("exceeds")) {
      return "The conversation is longer than "
          + target.model()
          + "'s context window (num_ctx "
          + target.numCtx()
          + "): "
          + detail;
    }
    return "Tool-calling model " + target.model() + " failed: " + detail;
  }
}
