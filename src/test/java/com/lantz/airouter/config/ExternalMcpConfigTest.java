package com.lantz.airouter.config;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.lantz.airouter.tools.ClusterToolDefinition;
import com.lantz.airouter.utils.ToolMode;
import com.lantz.mcpserver.ToolExecutor;
import com.lantz.mcpserver.pojo.ToolParameter;
import java.util.List;
import java.util.function.Predicate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("ExternalMcpConfig")
class ExternalMcpConfigTest {

  private ExternalMcpConfig config;

  @BeforeEach
  void setUp() {
    config = new ExternalMcpConfig();
  }

  private static ClusterToolDefinition tool(
      final String name, final ToolMode usage, final ToolExecutor executor) {
    return new ClusterToolDefinition(
        name,
        "description of " + name,
        List.of(new ToolParameter("p", "desc")),
        Predicate.not(String::isEmpty),
        executor,
        false,
        usage,
        "external");
  }

  private static ClusterToolDefinition tool(final String name, final ToolMode usage) {
    return tool(name, usage, (args, key) -> null);
  }

  @Test
  @DisplayName("filterTools sets needsNarration=true for get_weather_forecast")
  void weatherForecastGetsNarration() {
    List<ClusterToolDefinition> result =
        config.filterTools(List.of(tool("get_weather_forecast", ToolMode.MCP)));

    assertEquals(1, result.size());
    assertTrue(result.get(0).needsNarration());
  }

  @Test
  @DisplayName("filterTools removes tools whose usage is overridden to NONE (hello_world)")
  void helloWorldRemovedByNoneOverride() {
    List<ClusterToolDefinition> result =
        config.filterTools(List.of(tool("hello_world", ToolMode.MCP)));

    assertTrue(result.isEmpty());
  }

  @Test
  @DisplayName("filterTools keeps tools not in the override map")
  void unknownToolPassesThrough() {
    List<ClusterToolDefinition> result =
        config.filterTools(List.of(tool("some_other_tool", ToolMode.MCP)));

    assertEquals(1, result.size());
    assertEquals("some_other_tool", result.get(0).name());
    assertFalse(result.get(0).needsNarration());
  }

  @Test
  @DisplayName("filterTools removes tools already set to NONE usage")
  void toolAlreadyNoneIsRemoved() {
    List<ClusterToolDefinition> result =
        config.filterTools(List.of(tool("disabled_tool", ToolMode.NONE)));

    assertTrue(result.isEmpty());
  }

  @Test
  @DisplayName("filterTools handles empty list")
  void emptyList() {
    assertTrue(config.filterTools(List.of()).isEmpty());
  }

  @Test
  @DisplayName("filterTools handles multiple tools mixed")
  void multipleToolsMixed() {
    List<ClusterToolDefinition> result =
        config.filterTools(
            List.of(
                tool("get_weather_forecast", ToolMode.MCP),
                tool("hello_world", ToolMode.MCP),
                tool("generate_image", ToolMode.MCP)));

    assertEquals(2, result.size());
    assertTrue(result.stream().anyMatch(t -> "get_weather_forecast".equals(t.name())));
    assertTrue(result.stream().anyMatch(t -> "generate_image".equals(t.name())));
    assertTrue(result.stream().noneMatch(t -> "hello_world".equals(t.name())));
  }

  @Test
  @DisplayName("getWeatherForecast returns text from executor when tool is present")
  void getWeatherForecastExecutorPresent() throws Exception {
    ArrayNode fakeResult = JsonNodeFactory.instance.arrayNode();
    fakeResult.addObject().put("text", "Sunny, 72F");

    ToolExecutor executor = (args, key) -> fakeResult;
    config.filterTools(List.of(tool("get_weather_forecast", ToolMode.MCP, executor)));

    java.lang.reflect.Method method =
        ExternalMcpConfig.class.getDeclaredMethod("getWeatherForecast", String.class);
    method.setAccessible(true);
    String result = (String) method.invoke(config, "London");
    assertEquals("Sunny, 72F", result);
  }

  @Test
  @DisplayName("getWeatherForecast returns fallback message when tool is absent")
  void getWeatherForecastToolAbsent() throws Exception {
    config.filterTools(List.of(tool("some_other_tool", ToolMode.MCP)));

    java.lang.reflect.Method method =
        ExternalMcpConfig.class.getDeclaredMethod("getWeatherForecast", String.class);
    method.setAccessible(true);
    String result = (String) method.invoke(config, "London");
    assertTrue(result.contains("not available") || result.contains("missing"));
  }
}
