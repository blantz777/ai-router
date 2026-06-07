package com.lantz.protocol.interfaces;

import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingClass;
import com.fasterxml.jackson.databind.JsonNode;
import com.lantz.mcpserver.pojo.ToolDefinition;

import java.util.List;

/**
 * Supplies deployment-specific configuration to the generic router infrastructure.
 *
 * <p>Implement this interface and register the implementation as a Spring bean to
 * configure the model catalogue, external MCP tool list, and any other
 * deployment-specific behaviour.</p>
 *
 * <p>The private-cluster implementation is
 * {@link com.lantz.airouter.config.ClusterConfig}.</p>
 */
@ConditionalOnMissingClass("com.lantz.protocol.LocalConfig")
public interface LocalConfig {

    /**
     * Returns the models to advertise in the {@code GET /v1/models} response.
     *
     * <p>Each element is a two-element {@code String[]} of {@code {id, description}}.
     * The {@code id} becomes the OpenAI model identifier; {@code description} is
     * included as a non-standard field for human readability.</p>
     *
     * @return array of {@code [id, description]} pairs
     */
    String[][] getModelsList();

    /**
     * Returns all tool definitions from external MCP servers connected by this
     * deployment.
     *
     * <p>These are merged with the internal cluster tools in {@code McpTools} to
     * form the complete tool catalogue served to MCP clients.</p>
     *
     * @return list of all external tool definitions
     */
    List<ToolDefinition> allToolDefinitions();

    /**
     * Builds the prompt message injected into the conversation when a slash command
     * invokes an external tool.
     *
     * <p>Returns a tool-specific natural-language string that triggers the router's
     * keyword-detection predicate and reads well as a narration question.
     * Returns {@code null} for tools with no custom template; the caller falls back
     * to the generic {@code McpToolProvider.buildPromptMessage} default.</p>
     *
     * @param tool the external tool definition
     * @param args the argument values supplied by the user
     * @return a prompt message string, or {@code null} to use the generic default
     */
    String buildPromptMessage(ToolDefinition tool, JsonNode args);

    /**
     * System prompt injected into every direct Ollama streaming call.
     * Keep in sync with the {@code @SystemMessage} on {@code FastAgent}.
     *
     * @return the system prompt string
     */
    String getSystemMessage();

    /**
     * Base URL of the default (fast) Ollama node, e.g. {@code "http://10.0.1.251:11434"}.
     *
     * @return the base URL string
     */
    String getDefaultModelUrl();

    /**
     * Model name of the default (fast) Ollama model, e.g. {@code "qwen2.5:7b"}.
     *
     * @return the model name string
     */
    String getDefaultModelName();

    /**
     * Request timeout for the default model, e.g. {@code "180s"}.
     *
     * @return the timeout string
     */
    String getDefaultModelTimeout();

    /**
     * Returns {@link #getDefaultModelTimeout()} converted to milliseconds,
     * for use as an SSE emitter timeout.  Falls back to 180 000 ms on parse failure.
     *
     * @return timeout in milliseconds
     */
    default long getDefaultModelTimeoutMs() {
        String t = getDefaultModelTimeout();
        if (t != null && t.endsWith("s")) {
            try { return Long.parseLong(t.substring(0, t.length() - 1)) * 1000L; }
            catch (NumberFormatException ignored) {}
        }
        return 180_000L;
    }
}
