package com.lantz.airouter.utils;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.lantz.airouter.tools.ClusterToolDefinition;
import com.lantz.mcp.api.ToolExecutor;
import com.lantz.mcp.api.ToolParameter;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.model.chat.request.json.JsonBooleanSchema;
import dev.langchain4j.model.chat.request.json.JsonIntegerSchema;
import dev.langchain4j.model.chat.request.json.JsonNumberSchema;
import dev.langchain4j.model.chat.request.json.JsonStringSchema;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class LlmToolAdapterMutationTest {

  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

  @BeforeEach
  void add() {
    Metrics.globalRegistry.clear();
    Metrics.addRegistry(registry);
  }

  @AfterEach
  void remove() {
    Metrics.removeRegistry(registry);
  }

  private static ClusterToolDefinition def(
      final String name, final List<ToolParameter> params, final ToolExecutor exec) {
    return new ClusterToolDefinition(name, "d", params, p -> true, exec);
  }

  private static dev.langchain4j.service.tool.ToolExecutor only(
      final ClusterToolDefinition tool, final LlmToolAdapter.Conversation conversation) {
    return LlmToolAdapter.toLangChain4jTools(List.of(tool), null, conversation)
        .values()
        .iterator()
        .next();
  }

  private static ToolExecutionRequest request(final String name, final String args) {
    return ToolExecutionRequest.builder().name(name).arguments(args).build();
  }

  private double count(final String tool, final String outcome) {
    var c =
        registry
            .find("router.tool.calls")
            .tags("tool", tool, "server", "internal", "outcome", outcome)
            .counter();
    return c == null ? 0 : c.count();
  }

  @Test
  void parameterTypesMapToSchemaTypes() {
    ClusterToolDefinition tool =
        def(
            "typed",
            List.of(
                new ToolParameter("i", "int", false, ToolParameter.Type.INTEGER),
                new ToolParameter("n", "num", false, ToolParameter.Type.NUMBER),
                new ToolParameter("b", "bool", false, ToolParameter.Type.BOOLEAN),
                new ToolParameter("s", "str")),
            (a, k) -> null);
    ToolSpecification spec =
        LlmToolAdapter.toLangChain4jTools(List.of(tool)).keySet().iterator().next();
    var props = spec.parameters().properties();
    assertThat(props.get("i")).isInstanceOf(JsonIntegerSchema.class);
    assertThat(props.get("n")).isInstanceOf(JsonNumberSchema.class);
    assertThat(props.get("b")).isInstanceOf(JsonBooleanSchema.class);
    assertThat(props.get("s")).isInstanceOf(JsonStringSchema.class);
  }

  @Test
  void nullMemoryIdNeverAsksForAConversation() {
    List<String> asked = new ArrayList<>();
    ClusterToolDefinition tool =
        def(
            "web_search",
            List.of(new ToolParameter("query", "q")),
            (a, k) -> ClusterMcpTools.textContent("r"));
    String out =
        only(
                tool,
                sid -> {
                  asked.add(String.valueOf(sid));
                  return List.of();
                })
            .execute(request("web_search", "{\"query\":\"cats\"}"), null);
    assertThat(out).contains("r");
    assertThat(asked).isEmpty();
  }

  @Test
  void heldOutboundCallIsCounted() {
    ClusterToolDefinition tool =
        def("fetch_page", List.of(new ToolParameter("url", "u")), (a, k) -> null);
    String out =
        only(tool, sid -> List.of())
            .execute(request("fetch_page", "{\"url\":\"https://e.x/\"}"), "s");
    assertThat(out).contains("was not run");
    assertThat(count("fetch_page", "held")).isEqualTo(1);
  }

  @Test
  void successAndFailureAreTimedAndCounted() {
    ClusterToolDefinition ok = def("good", List.of(), (a, k) -> ClusterMcpTools.textContent("x"));
    ClusterToolDefinition bad =
        def(
            "bad",
            List.of(),
            (a, k) -> {
              throw new IllegalStateException("nope");
            });
    only(ok, sid -> List.of()).execute(request("good", "{}"), "s");
    assertThat(only(bad, sid -> List.of()).execute(request("bad", "{}"), "s")).contains("nope");
    assertThat(count("good", "ok")).isEqualTo(1);
    assertThat(count("bad", "error")).isEqualTo(1);
    for (String name : List.of("good", "bad")) {
      assertThat(
              registry
                  .find("router.tool.duration")
                  .tag("tool", name)
                  .timer()
                  .totalTime(TimeUnit.SECONDS))
          .isLessThan(60);
    }
  }

  @Test
  void onlyTextBlocksAreJoined() {
    ArrayNode content =
        JsonNodeFactory.instance
            .arrayNode()
            .add(JsonNodeFactory.instance.objectNode().put("type", "image").put("text", "img"))
            .add(JsonNodeFactory.instance.objectNode().put("type", "text").put("text", "words"));
    ClusterToolDefinition tool = def("mixed", List.of(), (a, k) -> content);
    assertThat(only(tool, sid -> List.of()).execute(request("mixed", "{}"), "s"))
        .isEqualTo("words");
  }
}
