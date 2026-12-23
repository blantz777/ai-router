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
import com.fasterxml.jackson.databind.node.TextNode;
import java.io.IOException;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import net.blantz.airouter.config.LocalConfig;
import net.blantz.airouter.gate.BackgroundChat;
import net.blantz.airouter.gate.NodeGates;
import net.blantz.airouter.gate.Priority;
import net.blantz.airouter.registry.BackendEntry;
import net.blantz.airouter.registry.BackendRegistry;
import net.blantz.airouter.registry.BackendType;
import net.blantz.protocol.backend.ChatEvent;
import net.blantz.protocol.backend.ChatRequest;
import net.blantz.protocol.backend.ChatSink;
import net.blantz.protocol.backend.ChatTurn;
import net.blantz.protocol.backend.Protocol;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Structured output on the local routes (Ai-router#14): a request that asks for JSON (OpenAI {@code
 * response_format}, Anthropic {@code output_config.format}, Ollama {@code format}) is answered by
 * one Ollama call with that {@code format}, so the model's output is held to the schema. The agents
 * can't pass a format, and an extraction needs no conversation memory, so this bypasses both: the
 * client's system message, its earlier turns and the prompt go to the model the request names (a
 * role alias, or a model an Ollama node serves), else the fast model, at {@code interactive}
 * priority in that node's gate. Cloud aliases and the pass-through routes (Apple, vision, which
 * forward {@code response_format} themselves) are left alone.
 */
@Component
public class StructuredOutputService {

  private static final Logger log = LoggerFactory.getLogger(StructuredOutputService.class);

  /** Answer length when the request names none. */
  static final int DEFAULT_MAX_TOKENS = 2048;

  /** The most a request may ask for. */
  static final int MAX_TOKENS = 8192;

  private final BackendRegistry registry;
  private final LocalConfig localConfig;
  private final int fastNumCtx;
  private final ObjectMapper mapper = new ObjectMapper();
  private NodeGates gates = NodeGates.ungated();

  /**
   * Creates the service.
   *
   * @param registry the backends
   * @param localConfig the fast node (the default)
   * @param fastNumCtx the fast model's context ({@code ollama.stream.num-ctx})
   */
  public StructuredOutputService(
      final BackendRegistry registry,
      final LocalConfig localConfig,
      @Value("${ollama.stream.num-ctx:32768}") final int fastNumCtx) {
    this.registry = registry;
    this.localConfig = localConfig;
    this.fastNumCtx = fastNumCtx;
  }

  /**
   * Makes each call wait for a slot on its node.
   *
   * @param gates the gates
   */
  @Autowired(required = false)
  void setNodeGates(final NodeGates gates) {
    this.gates = gates;
  }

  /** Where a structured request goes. */
  record Target(String url, String model, int numCtx, String timeout) {}

  /**
   * Whether this service answers the request: it asks for JSON and goes to a local model.
   *
   * @param request the request
   * @return {@code true} to call {@link #answer}
   */
  public boolean handles(final ChatRequest request) {
    return format(request).isPresent() && target(request.model()).isPresent();
  }

  /**
   * Answers a structured request in one piece, with the token counts.
   *
   * @param request the request ({@link #handles} said yes)
   * @param sink receives the answer
   */
  public void answer(final ChatRequest request, final ChatSink sink) {
    final JsonNode format = format(request).orElseThrow();
    final Target t = target(request.model()).orElseThrow();
    net.blantz.airouter.feedback.RequestTrace.model(t.model());
    final BackgroundChat chat =
        new BackgroundChat(t.url(), t.model(), t.numCtx(), timeout(t.timeout()));
    chat.setNodeGates(gates);
    log.info(
        "StructuredOutput → {} model={} format={}",
        t.url(),
        t.model(),
        format.isTextual() ? format.asText() : "schema");
    try {
      final BackgroundChat.Reply reply =
          chat.call(
              messages(request),
              format,
              maxTokens(Objects.requireNonNull(request.rawBody(), "format() saw a body")),
              Priority.INTERACTIVE);
      sink.text(reply.text());
      sink.accept(new ChatEvent.Done(reply.outputTokens(), reply.inputTokens()));
    } catch (IOException e) {
      throw new IllegalStateException(
          "Structured output from " + t.model() + " failed: " + e.getMessage(), e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted waiting for structured output", e);
    }
  }

  /**
   * The Ollama {@code format} a request asks for: a JSON schema, or {@code "json"} for any JSON.
   *
   * @param request the request
   * @return the format, empty when the request doesn't ask for JSON
   */
  static Optional<JsonNode> format(final ChatRequest request) {
    final JsonNode body = request.rawBody();
    if (body == null) return Optional.empty();
    if (request.protocol() == Protocol.OPENAI) {
      final JsonNode rf = body.path("response_format");
      final String type = rf.path("type").asText("");
      if ("json_schema".equals(type) && rf.path("json_schema").path("schema").isObject()) {
        return Optional.of(rf.path("json_schema").path("schema"));
      }
      return "json_object".equals(type) ? Optional.of(TextNode.valueOf("json")) : Optional.empty();
    }
    if (request.protocol() == Protocol.ANTHROPIC) {
      final JsonNode f = body.path("output_config").path("format");
      if (f.isMissingNode() || f.isNull()) return Optional.empty();
      return Optional.of(f.path("schema").isObject() ? f.path("schema") : TextNode.valueOf("json"));
    }
    if (request.protocol() == Protocol.OLLAMA) {
      final JsonNode f = body.path("format");
      if (f.isObject()) return Optional.of(f);
      return "json".equals(f.asText("")) ? Optional.of(TextNode.valueOf("json")) : Optional.empty();
    }
    return Optional.empty();
  }

  /** The local model a request names, else the fast model; empty for a cloud or pass-through. */
  Optional<Target> target(final @Nullable String modelHint) {
    final String hint = modelHint == null ? "" : modelHint.strip();
    final Role alias = RouteResolver.SHORT_ALIASES.get(hint.toLowerCase(java.util.Locale.ROOT));
    if (alias != null) {
      final String role =
          switch (alias) {
            case PLAN, CODE, REVIEW, STRONG -> alias.key();
            case FAST, RAG, AUTO -> Role.FAST.key();
            default -> null; // cloud aliases, Apple, vision
          };
      if (role == null) return Optional.empty();
      final Optional<BackendEntry> b =
          registry.findByRole(role).filter(e -> e.type() == BackendType.OLLAMA);
      return b.isPresent() ? b.map(StructuredOutputService::of) : Optional.of(fast());
    }
    if (!hint.isEmpty()) {
      final Optional<BackendEntry> served = registry.resolve(hint).stream().findFirst();
      if (served.isPresent()) {
        return served.get().type() == BackendType.OLLAMA
            ? Optional.of(
                new Target(served.get().url(), hint, served.get().numCtx(), served.get().timeout()))
            : Optional.empty();
      }
    }
    return Optional.of(fast());
  }

  private static Target of(final BackendEntry b) {
    return new Target(b.url(), b.defaultModel(), b.numCtx(), b.timeout());
  }

  private Target fast() {
    return new Target(
        localConfig.getDefaultModelUrl(),
        localConfig.getDefaultModelName(),
        fastNumCtx,
        localConfig.getDefaultModelTimeout());
  }

  /** The client's system message, its earlier turns and the prompt. */
  ArrayNode messages(final ChatRequest request) {
    final ArrayNode messages = mapper.createArrayNode();
    final String system = system(request);
    if (!system.isBlank()) messages.addObject().put("role", "system").put("content", system);
    for (final ChatTurn t : request.history()) {
      messages
          .addObject()
          .put("role", "assistant".equals(t.role()) ? "assistant" : "user")
          .put("content", t.text());
    }
    messages.addObject().put("role", "user").put("content", request.prompt());
    return messages;
  }

  /** The client's own system text: Anthropic {@code system}, else its system messages. */
  static String system(final ChatRequest request) {
    final JsonNode body = Objects.requireNonNull(request.rawBody(), "format() saw a body");
    final StringBuilder sb = new StringBuilder();
    if (request.protocol() == Protocol.ANTHROPIC) {
      final JsonNode sys = body.path("system");
      if (sys.isTextual()) return sys.asText();
      for (final JsonNode block : sys) sb.append(block.path("text").asText(""));
      return sb.toString();
    }
    for (final JsonNode m : body.path("messages")) {
      if ("system".equals(m.path("role").asText(""))) {
        final JsonNode c = m.path("content");
        if (c.isTextual()) {
          sb.append(c.asText()).append('\n');
        } else {
          for (final JsonNode part : c) sb.append(part.path("text").asText(""));
        }
      }
    }
    return sb.toString().strip();
  }

  /** {@code max_tokens} / {@code max_completion_tokens} / {@code options.num_predict}, capped. */
  static int maxTokens(final JsonNode body) {
    for (final JsonNode n :
        new JsonNode[] {
          body.path("max_completion_tokens"),
          body.path("max_tokens"),
          body.path("options").path("num_predict")
        }) {
      if (n.canConvertToInt() && n.asInt() > 0) return Math.min(n.asInt(), MAX_TOKENS);
    }
    return DEFAULT_MAX_TOKENS;
  }

  private static Duration timeout(final String t) {
    if (t != null && t.matches("\\d+s")) {
      return Duration.ofSeconds(Long.parseLong(t.substring(0, t.length() - 1)));
    }
    return Duration.ofSeconds(120);
  }
}
