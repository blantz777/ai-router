package com.lantz.airouter.utils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.lantz.airouter.tools.ClusterToolDefinition;
import com.lantz.mcpserver.pojo.ToolParameter;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.service.tool.ToolExecutor;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("LlmToolAdapter")
class LlmToolAdapterTest {

  private static ArrayNode textContent(final String text) {
    return JsonNodeFactory.instance
        .arrayNode()
        .add(JsonNodeFactory.instance.objectNode().put("type", "text").put("text", text));
  }

  private static ToolExecutor singleExecutor(final ClusterToolDefinition tool) {
    return LlmToolAdapter.toLangChain4jTools(List.of(tool)).values().iterator().next();
  }

  @Test
  @DisplayName("builds a ToolSpecification with a required string property per parameter")
  void buildsSpecificationWithParameters() {
    final ClusterToolDefinition tool =
        new ClusterToolDefinition(
            "web_search",
            "Search the web",
            List.of(new ToolParameter("query", "The search query")),
            p -> true,
            (args, key) -> textContent("ok"));

    final Map<ToolSpecification, ToolExecutor> result =
        LlmToolAdapter.toLangChain4jTools(List.of(tool));

    assertEquals(1, result.size());
    final ToolSpecification spec = result.keySet().iterator().next();
    assertEquals("web_search", spec.name());
    assertEquals("Search the web", spec.description());
    assertTrue(spec.parameters().properties().containsKey("query"));
    assertEquals(List.of("query"), spec.parameters().required());
  }

  @Test
  @DisplayName(
      "builds a ToolSpecification with no required properties when the tool takes no parameters")
  void buildsSpecificationWithoutParameters() {
    final ClusterToolDefinition tool =
        new ClusterToolDefinition(
            "activate_skill",
            "Loads a skill",
            List.of(),
            p -> true,
            (args, key) -> textContent("ok"));

    final ToolSpecification spec =
        LlmToolAdapter.toLangChain4jTools(List.of(tool)).keySet().iterator().next();

    assertTrue(spec.parameters().properties().isEmpty());
    assertTrue(spec.parameters().required().isEmpty());
  }

  @Test
  @DisplayName("excludes an optional parameter from the required list but keeps it in properties")
  void excludesOptionalParameterFromRequiredList() {
    final ClusterToolDefinition tool =
        new ClusterToolDefinition(
            "hello_world",
            "Greets someone",
            List.of(
                new ToolParameter("greeting", "The greeting word"),
                new ToolParameter("name", "The name to greet", true)),
            p -> true,
            (args, key) -> textContent("ok"));

    final ToolSpecification spec =
        LlmToolAdapter.toLangChain4jTools(List.of(tool)).keySet().iterator().next();

    assertTrue(spec.parameters().properties().containsKey("name"));
    assertEquals(List.of("greeting"), spec.parameters().required());
  }

  @Test
  @DisplayName(
      "executor parses JSON arguments, delegates to the tool, and joins text content blocks")
  void executorDelegatesAndJoinsTextBlocks() throws Exception {
    final ArrayNode content =
        JsonNodeFactory.instance
            .arrayNode()
            .add(JsonNodeFactory.instance.objectNode().put("type", "text").put("text", "first"))
            .add(JsonNodeFactory.instance.objectNode().put("type", "text").put("text", "second"));

    final ClusterToolDefinition tool =
        new ClusterToolDefinition(
            "web_search",
            "Search the web",
            List.of(new ToolParameter("query", "query")),
            p -> true,
            (args, key) -> {
              assertEquals("hi", args.path("query").asText());
              assertEquals("session-1", key);
              return content;
            });

    final ToolExecutionRequest request =
        ToolExecutionRequest.builder().name("web_search").arguments("{\"query\":\"hi\"}").build();

    final String result = singleExecutor(tool).execute(request, "session-1");

    assertEquals("first\nsecond", result);
  }

  @Test
  @DisplayName("executor passes a null memory key through when memoryId is null")
  void executorHandlesNullMemoryId() throws Exception {
    final ClusterToolDefinition tool =
        new ClusterToolDefinition(
            "web_search",
            "Search the web",
            List.of(new ToolParameter("query", "query")),
            p -> true,
            (args, key) -> {
              assertNull(key);
              return textContent("ok");
            });

    final ToolExecutionRequest request =
        ToolExecutionRequest.builder().name("web_search").arguments("{\"query\":\"hi\"}").build();

    singleExecutor(tool).execute(request, null);
  }

  @Test
  @DisplayName("executor falls back to the raw content JSON when no text blocks are present")
  void executorFallsBackToRawJsonWithoutTextBlocks() throws Exception {
    final ArrayNode content =
        JsonNodeFactory.instance
            .arrayNode()
            .add(JsonNodeFactory.instance.objectNode().put("type", "image").put("url", "x.png"));

    final ClusterToolDefinition tool =
        new ClusterToolDefinition(
            "generate_image", "Generates an image", List.of(), p -> true, (args, key) -> content);

    final ToolExecutionRequest request =
        ToolExecutionRequest.builder().name("generate_image").arguments("{}").build();

    final String result = singleExecutor(tool).execute(request, "session-1");

    assertEquals(content.toString(), result);
  }

  @Test
  @DisplayName("executor catches exceptions from the underlying tool and returns a failure message")
  void executorCatchesExceptions() {
    final ClusterToolDefinition tool =
        new ClusterToolDefinition(
            "web_search",
            "Search the web",
            List.of(new ToolParameter("query", "query")),
            p -> true,
            (args, key) -> {
              throw new IllegalStateException("boom");
            });

    final ToolExecutionRequest request =
        ToolExecutionRequest.builder().name("web_search").arguments("{\"query\":\"hi\"}").build();

    final String result = singleExecutor(tool).execute(request, "session-1");

    assertEquals("Tool 'web_search' failed: boom", result);
  }
}
