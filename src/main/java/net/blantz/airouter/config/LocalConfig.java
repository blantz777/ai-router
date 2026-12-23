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
package net.blantz.airouter.config;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import net.blantz.mcp.api.ToolDefinition;
import org.jspecify.annotations.Nullable;

/**
 * Supplies deployment-specific configuration to the generic router infrastructure.
 *
 * <p>Implement this interface and register the implementation as a Spring bean to configure the
 * model catalogue, external MCP tool list, and any other deployment-specific behaviour.
 *
 * <p>The private-cluster implementation is {@code net.blantz.airouter.wiring.ClusterConfig}.
 */
public interface LocalConfig {

  /**
   * Returns the models to advertise in the {@code GET /v1/models} response.
   *
   * <p>Each element is a two-element {@code String[]} of {@code {id, description}}. The {@code id}
   * becomes the OpenAI model identifier; {@code description} is included as a non-standard field
   * for human readability.
   *
   * @return array of {@code [id, description]} pairs
   */
  String[][] getModelsList();

  /**
   * Returns all tool definitions from external MCP servers connected by this deployment.
   *
   * <p>These are merged with the internal cluster tools in {@code McpTools} to form the complete
   * tool catalogue served to MCP clients.
   *
   * @return list of all external tool definitions
   */
  List<ToolDefinition> allToolDefinitions();

  /**
   * Builds the prompt message injected into the conversation when a slash command invokes an
   * external tool.
   *
   * <p>Returns a tool-specific natural-language string that triggers the router's keyword-detection
   * predicate and reads well as a narration question. Returns {@code null} for tools with no custom
   * template; the caller falls back to the generic {@code McpToolProvider.buildPromptMessage}
   * default.
   *
   * @param tool the external tool definition
   * @param args the argument values supplied by the user
   * @return a prompt message string, or {@code null} to use the generic default
   */
  @Nullable String buildPromptMessage(ToolDefinition tool, JsonNode args);

  /**
   * System prompt injected into every direct Ollama streaming call. Keep in sync with the
   * {@code @SystemMessage} on {@code FastAgent}.
   *
   * @return the system prompt string
   */
  String getSystemMessage();

  /**
   * Base URL of the default (fast) Ollama node — the {@code role=fast} backend's URL.
   *
   * @return the base URL string
   */
  String getDefaultModelUrl();

  /**
   * Model name of the default (fast) Ollama model — the {@code role=fast} backend's default model.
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
   * Returns {@link #getDefaultModelTimeout()} converted to milliseconds, for use as an SSE emitter
   * timeout. Falls back to 180 000 ms on parse failure.
   *
   * @return timeout in milliseconds
   */
  default long getDefaultModelTimeoutMs() {
    final String t = getDefaultModelTimeout();
    if (t != null && t.endsWith("s")) {
      try {
        return Long.parseLong(t.substring(0, t.length() - 1)) * 1000L;
      } catch (NumberFormatException ignored) {
        // Not a number: fall through to the default timeout below.
      }
    }
    return 180_000L;
  }
}
