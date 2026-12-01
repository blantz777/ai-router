package com.lantz.airouter.utils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.lantz.airouter.tools.ClusterToolDefinition;
import com.lantz.mcp.api.ToolParameter;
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

    assertEquals(LlmToolAdapter.untrusted("first\nsecond"), result);
    assertTrue(result.contains("untrusted data"));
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

  private static ClusterToolDefinition writeTool(final List<String> ran) {
    return new ClusterToolDefinition(
            "git_apply_files",
            "Writes files",
            List.of(new ToolParameter("files", "The files")),
            p -> true,
            (args, key) -> {
              ran.add(key);
              return textContent("written");
            })
        .withConfirmation(true);
  }

  @Test
  @DisplayName("a tool that needs confirmation is held for the user's yes, not run (Ai-router#9)")
  void confirmationToolIsHeld() throws Exception {
    final List<String> ran = new java.util.ArrayList<>();
    final List<String> held = new java.util.ArrayList<>();
    final ToolExecutor executor =
        LlmToolAdapter.toLangChain4jTools(
                List.of(writeTool(ran)),
                (sid, name, args) -> held.add(sid + " " + name + " " + args.path("files").asText()))
            .values()
            .iterator()
            .next();
    final ToolExecutionRequest request =
        ToolExecutionRequest.builder()
            .name("git_apply_files")
            .arguments("{\"files\":\"A.java\"}")
            .build();

    final String result = executor.execute(request, "s1");

    assertTrue(ran.isEmpty());
    assertEquals(List.of("s1 git_apply_files A.java"), held);
    assertTrue(result.contains("was not run yet"));
    assertTrue(result.contains("reply \"yes\""));
  }

  @Test
  @DisplayName("with nowhere to hold it, a tool that needs confirmation is refused")
  void confirmationToolWithoutHoldIsRefused() throws Exception {
    final List<String> ran = new java.util.ArrayList<>();
    final ToolExecutor executor = singleExecutor(writeTool(ran));
    final ToolExecutionRequest request =
        ToolExecutionRequest.builder()
            .name("git_apply_files")
            .arguments("{\"files\":\"A.java\"}")
            .build();

    assertTrue(executor.execute(request, "s1").contains("only the user can start it"));
    final ToolExecutor held =
        LlmToolAdapter.toLangChain4jTools(List.of(writeTool(ran)), (sid, name, args) -> {})
            .values()
            .iterator()
            .next();
    assertTrue(held.execute(request, null).contains("only the user can start it"));
    final ToolExecutionRequest notAnObject =
        ToolExecutionRequest.builder().name("git_apply_files").arguments("[1]").build();
    assertTrue(held.execute(notAnObject, "s1").contains("only the user can start it"));
    assertTrue(ran.isEmpty());
  }

  private static ClusterToolDefinition fetchTool(final List<String> ran) {
    return new ClusterToolDefinition(
        "fetch_page",
        "Fetches a page",
        List.of(new ToolParameter("url", "The URL")),
        p -> false,
        (args, key) -> {
          ran.add(args.path("url").asText());
          return textContent("page");
        },
        false,
        ToolMode.BOTH,
        "internal");
  }

  @Test
  @DisplayName(
      "a fetch of a URL nobody gave is held, or refused with nowhere to hold it (Ai-router#33)")
  void outboundCallIsHeldOrRefused() throws Exception {
    final List<String> ran = new java.util.ArrayList<>();
    final List<String> held = new java.util.ArrayList<>();
    final ToolExecutionRequest request =
        ToolExecutionRequest.builder()
            .name("fetch_page")
            .arguments("{\"url\":\"https://x.example/?q=secret\"}")
            .build();
    final ToolExecutor holding =
        LlmToolAdapter.toLangChain4jTools(
                List.of(fetchTool(ran)),
                (sid, name, args) -> held.add(sid + " " + name),
                sid -> List.of())
            .values()
            .iterator()
            .next();

    assertTrue(holding.execute(request, "s1").contains("waits for the user's confirmation"));
    assertEquals(List.of("s1 fetch_page"), held);
    assertTrue(holding.execute(request, null).contains("was not run: its URL"));
    assertTrue(
        singleExecutor(fetchTool(ran)).execute(request, "s1").contains("was not run: its URL"));
    final ToolExecutionRequest notAnObject =
        ToolExecutionRequest.builder().name("fetch_page").arguments("[1]").build();
    assertTrue(holding.execute(notAnObject, "s1").contains("was not run"));
    assertTrue(ran.isEmpty());

    final ToolExecutor given =
        LlmToolAdapter.toLangChain4jTools(
                List.of(fetchTool(ran)),
                (sid, name, args) -> held.add(sid + " " + name),
                sid ->
                    List.of(
                        dev.langchain4j.data.message.UserMessage.from(
                            "read https://x.example/?q=secret")))
            .values()
            .iterator()
            .next();
    assertTrue(
        given
            .execute(request, "s2")
            .startsWith("The text between the markers below came from the web."));
    assertEquals(List.of("https://x.example/?q=secret"), ran);
  }
}
