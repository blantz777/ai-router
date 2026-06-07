package com.lantz.protocol.utils;

import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingClass;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lantz.protocol.interfaces.LocalConfig;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * Translates between Anthropic, OpenAI, and Ollama request/response wire formats.
 *
 * All wire-format logic lives here. Deployment-specific configuration
 * (e.g. the model catalogue) is supplied by the injected {@link LocalConfig}.
 *
 * Incoming formats:
 *   POST /v1/chat/completions  — OpenAI
 *   POST /v1/messages          — Anthropic
 *   POST /ollama/api/chat      — Ollama
 */
@Component
@ConditionalOnMissingClass("com.lantz.protocol.FormatAdapter")
public class FormatAdapter {

    @Value("${mcp.server.name:private-cluster}")
    private String serverName;

    private final LocalConfig    localConfig;
    private final ObjectMapper   mapper = new ObjectMapper();

    /**
     * Creates a {@code FormatAdapter} with the given deployment configuration.
     *
     * @param localConfig deployment-specific configuration (model catalogue, server name, etc.)
     */
    public FormatAdapter(LocalConfig localConfig) {
        this.localConfig = localConfig;
    }

    /** Wire formats supported by this adapter. */
    public enum Format {
        /** OpenAI {@code /v1/chat/completions} wire format. */
        OPENAI,
        /** Anthropic {@code /v1/messages} wire format. */
        ANTHROPIC,
        /** Ollama {@code /api/chat} wire format. */
        OLLAMA
    }

    // ── Inbound normalisation ─────────────────────────────────────────────────

    /**
     * Extracts the last user message from any supported wire format as a plain string.
     *
     * @param body   the parsed request body
     * @param format the wire format of the request
     * @return the last user message text, or an empty string if not found
     */
    public String extractPrompt(JsonNode body, Format format) {
        return switch (format) {
            case OPENAI, OLLAMA -> extractLastUserContent(body.path("messages"));
            case ANTHROPIC -> {
                JsonNode messages = body.path("messages");
                yield extractLastUserContent(messages);
            }
        };
    }

    /**
     * Extracts the conversation id from an OpenAI-format body (used for OpenWebUI session ID).
     *
     * @param body the parsed request body
     * @return the conversation ID, or {@code null} if absent
     */
    public String extractConversationId(JsonNode body) {
        JsonNode id = body.path("id");
        return id.isMissingNode() ? null : id.asText(null);
    }

    /**
     * Extracts the model hint from the request body, if present.
     *
     * @param body the parsed request body
     * @return the model name string, or {@code null} if absent
     */
    public String extractModel(JsonNode body) {
        JsonNode model = body.path("model");
        return model.isMissingNode() ? null : model.asText(null);
    }

    // ── Outbound wrapping ─────────────────────────────────────────────────────

    /**
     * Wraps a plain text response in the OpenAI chat completions format.
     *
     * @param responseText the assistant's reply text
     * @param model        the model name to embed in the response
     * @return an OpenAI-format {@code chat.completion} object
     */
    public ObjectNode wrapOpenAi(String responseText, String model) {
        ObjectNode root = mapper.createObjectNode();
        root.put("id", "chatcmpl-" + UUID.randomUUID().toString().replace("-", "").substring(0, 8));
        root.put("object", "chat.completion");
        root.put("created", System.currentTimeMillis() / 1000);
        root.put("model", model != null ? model : serverName);

        ObjectNode message = mapper.createObjectNode();
        message.put("role", "assistant");
        message.put("content", responseText);

        ObjectNode choice = mapper.createObjectNode();
        choice.put("index", 0);
        choice.set("message", message);
        choice.put("finish_reason", "stop");

        ArrayNode choices = mapper.createArrayNode();
        choices.add(choice);
        root.set("choices", choices);

        ObjectNode usage = mapper.createObjectNode();
        usage.put("prompt_tokens", 0);
        usage.put("completion_tokens", 0);
        usage.put("total_tokens", 0);
        root.set("usage", usage);

        return root;
    }

    /**
     * Wraps a plain text response in the Anthropic messages format.
     *
     * @param responseText the assistant's reply text
     * @param model        the model name to embed in the response
     * @return an Anthropic-format {@code message} object
     */
    public ObjectNode wrapAnthropic(String responseText, String model) {
        ObjectNode root = mapper.createObjectNode();
        root.put("id", "msg_" + UUID.randomUUID().toString().replace("-", "").substring(0, 24));
        root.put("type", "message");
        root.put("role", "assistant");
        root.put("model", model != null ? model : serverName);
        root.put("stop_reason", "end_turn");
        root.putNull("stop_sequence");

        ObjectNode textBlock = mapper.createObjectNode();
        textBlock.put("type", "text");
        textBlock.put("text", responseText);

        ArrayNode content = mapper.createArrayNode();
        content.add(textBlock);
        root.set("content", content);

        ObjectNode usage = mapper.createObjectNode();
        usage.put("input_tokens", 0);
        usage.put("output_tokens", 0);
        root.set("usage", usage);

        return root;
    }

    /**
     * Wraps a plain text response in the Ollama chat format.
     *
     * @param responseText the assistant's reply text
     * @param model        the model name to embed in the response
     * @return an Ollama-format chat response object
     */
    public ObjectNode wrapOllama(String responseText, String model) {
        ObjectNode root = mapper.createObjectNode();
        root.put("model", model != null ? model : serverName);
        root.put("created_at", java.time.Instant.now().toString());

        ObjectNode message = mapper.createObjectNode();
        message.put("role", "assistant");
        message.put("content", responseText);
        root.set("message", message);

        root.put("done", true);
        root.put("done_reason", "stop");
        return root;
    }

    // ── /v1/models list ───────────────────────────────────────────────────────

    /**
     * Builds the OpenAI-format {@code GET /v1/models} response using the
     * model entries supplied by the injected {@link LocalConfig}.
     *
     * @return the OpenAI-format model list object
     */
    public ObjectNode buildModelsList() {
        ObjectNode root = mapper.createObjectNode();
        root.put("object", "list");
        ArrayNode data = mapper.createArrayNode();
        for (String[] entry : localConfig.getModelsList()) {
            ObjectNode model = mapper.createObjectNode();
            model.put("id",          entry[0]);
            model.put("object",      "model");
            model.put("created",     0);
            model.put("owned_by",    serverName);
            model.put("description", entry[0]);
            data.add(model);
        }
        root.set("data", data);
        return root;
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private String extractLastUserContent(JsonNode messages) {
        if (!messages.isArray() || messages.isEmpty()) return "";
        for (int i = messages.size() - 1; i >= 0; i--) {
            JsonNode msg = messages.get(i);
            if ("user".equals(msg.path("role").asText(""))) {
                JsonNode content = msg.path("content");
                if (content.isTextual()) return content.asText();
                if (content.isArray()) {
                    StringBuilder sb = new StringBuilder();
                    for (JsonNode block : content) {
                        if ("text".equals(block.path("type").asText("")))
                            sb.append(block.path("text").asText(""));
                    }
                    return sb.toString();
                }
            }
        }
        return "";
    }
}
