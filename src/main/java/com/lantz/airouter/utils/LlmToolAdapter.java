package com.lantz.airouter.utils;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.lantz.airouter.tools.ClusterToolDefinition;
import com.lantz.mcp.api.ToolParameter;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.service.tool.ToolExecutor;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Adapts {@link ClusterToolDefinition}s to the {@link ToolSpecification}/{@link ToolExecutor} pairs
 * that LangChain4j's {@code AiServices.tools(Map)} expects.
 *
 * <p>{@code AiServices.tools(...)} only recognises {@code @Tool}-annotated methods on the objects
 * it's given. {@link ClusterToolDefinition} is a plain data holder (name, description, parameters,
 * executor) built from {@link com.lantz.airouter.tools.RouterTool}, so passing the list directly —
 * as {@code ClusterConfig} used to — registers nothing; LangChain4j finds no annotated methods and
 * silently skips every tool. This adapter builds the {@link ToolSpecification} (JSON schema) and
 * {@link ToolExecutor} (delegating back to the tool's own {@code com.lantz.mcp.api.ToolExecutor})
 * directly from the fields every {@code ClusterToolDefinition} already carries, so any tool with
 * {@code usage() == LLM} or {@code BOTH} becomes callable without hand-writing a parallel
 * {@code @Tool} method.
 */
public final class LlmToolAdapter {

  private static final Logger log = LoggerFactory.getLogger(LlmToolAdapter.class);
  private static final ObjectMapper MAPPER = new ObjectMapper();

  private LlmToolAdapter() {}

  /**
   * Converts each tool definition into a {@link ToolSpecification}/{@link ToolExecutor} pair,
   * suitable for {@code AiServices.builder(...).tools(...)}.
   *
   * @param tools the tool definitions to expose to the model (e.g. {@link
   *     ClusterMcpTools#llmTools()})
   * @return a map from tool specification to executor, one entry per input tool
   */
  public static Map<ToolSpecification, ToolExecutor> toLangChain4jTools(
      final List<ClusterToolDefinition> tools) {
    final Map<ToolSpecification, ToolExecutor> result = new LinkedHashMap<>();
    for (final ClusterToolDefinition tool : tools) {
      result.put(toSpecification(tool), toExecutor(tool));
    }
    return result;
  }

  private static ToolSpecification toSpecification(final ClusterToolDefinition tool) {
    final JsonObjectSchema.Builder schema = JsonObjectSchema.builder();
    final List<String> required = new java.util.ArrayList<>();
    for (final ToolParameter param : tool.parameters()) {
      switch (param.type()) {
        case INTEGER -> schema.addIntegerProperty(param.name(), param.description());
        case NUMBER -> schema.addNumberProperty(param.name(), param.description());
        case BOOLEAN -> schema.addBooleanProperty(param.name(), param.description());
        default -> schema.addStringProperty(param.name(), param.description());
      }
      if (!param.optional()) required.add(param.name());
    }
    schema.required(required);
    return ToolSpecification.builder()
        .name(tool.name())
        .description(tool.description())
        .parameters(schema.build())
        .build();
  }

  private static ToolExecutor toExecutor(final ClusterToolDefinition tool) {
    return (final ToolExecutionRequest request, final Object memoryId) -> {
      try {
        final JsonNode args = MAPPER.readTree(request.arguments());
        final String memoryKey = memoryId == null ? null : memoryId.toString();
        final ArrayNode content = tool.executor().execute(args, memoryKey);
        return asText(content);
      } catch (final Exception e) {
        log.warn("LlmToolAdapter: tool '{}' failed -- {}", tool.name(), e.getMessage());
        return "Tool '" + tool.name() + "' failed: " + e.getMessage();
      }
    };
  }

  /**
   * Flattens an MCP content-block array (as returned by {@code ToolExecutor.execute}) into a single
   * string for the model, joining every {@code {"type":"text","text":...}} block's text.
   *
   * @param content the MCP content-block array
   * @return the joined text, or the raw JSON if no text blocks are present
   */
  private static String asText(final ArrayNode content) {
    final StringBuilder sb = new StringBuilder();
    for (final JsonNode block : content) {
      if ("text".equals(block.path("type").asText(""))) {
        if (!sb.isEmpty()) sb.append('\n');
        sb.append(block.path("text").asText());
      }
    }
    return sb.isEmpty() ? content.toString() : sb.toString();
  }
}
