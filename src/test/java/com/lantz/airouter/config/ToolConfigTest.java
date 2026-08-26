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

@DisplayName("ToolConfig")
class ToolConfigTest {

  private ToolConfig config;

  @BeforeEach
  void setUp() {
    config = new ToolConfig();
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
  @DisplayName("filterTools keeps tools not in the override map")
  void unknownToolPassesThrough() {
    List<ClusterToolDefinition> result =
        config.filterTools(List.of(tool("some_other_tool", ToolMode.MCP)));

    assertEquals(1, result.size());
    assertEquals("some_other_tool", result.get(0).name());
    assertFalse(result.get(0).needsNarration());
  }

  @Test
  @DisplayName("filterTools removes tools already set to NONE usage (defensive)")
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
  @DisplayName("filterTools handles multiple tools mixed, narration applied selectively")
  void multipleToolsMixed() {
    List<ClusterToolDefinition> result =
        config.filterTools(
            List.of(
                tool("get_weather_forecast", ToolMode.MCP),
                tool("generate_image", ToolMode.MCP),
                tool("some_other_tool", ToolMode.MCP)));

    assertAll(
        () -> assertEquals(3, result.size()),
        () ->
            assertTrue(
                result.stream()
                    .filter(t -> "get_weather_forecast".equals(t.name()))
                    .findFirst()
                    .orElseThrow()
                    .needsNarration()),
        () ->
            assertFalse(
                result.stream()
                    .filter(t -> "generate_image".equals(t.name()))
                    .findFirst()
                    .orElseThrow()
                    .needsNarration()));
  }

  @Test
  @DisplayName("getWeatherForecast returns text from executor when tool is present")
  void getWeatherForecastExecutorPresent() throws Exception {
    ArrayNode fakeResult = JsonNodeFactory.instance.arrayNode();
    fakeResult.addObject().put("text", "Sunny, 72F");

    ToolExecutor executor = (args, key) -> fakeResult;
    config.filterTools(List.of(tool("get_weather_forecast", ToolMode.MCP, executor)));

    java.lang.reflect.Method method =
        ToolConfig.class.getDeclaredMethod("getWeatherForecast", String.class);
    method.setAccessible(true);
    String result = (String) method.invoke(config, "London");
    assertEquals("Sunny, 72F", result);
  }

  @Test
  @DisplayName("getWeatherForecast returns fallback message when tool is absent")
  void getWeatherForecastToolAbsent() throws Exception {
    config.filterTools(List.of(tool("some_other_tool", ToolMode.MCP)));

    java.lang.reflect.Method method =
        ToolConfig.class.getDeclaredMethod("getWeatherForecast", String.class);
    method.setAccessible(true);
    String result = (String) method.invoke(config, "London");
    assertTrue(result.contains("not available") || result.contains("missing"));
  }

  // ── isDisabled / disabledNames ────────────────────────────────────────────

  @Test
  @DisplayName("disabledNames defaults to empty and isDisabled is false for any name")
  void disabledNamesDefaultEmpty() {
    assertAll(
        () -> assertTrue(config.getDisabledNames().isEmpty()),
        () -> assertFalse(config.isDisabled("anything")));
  }

  @Test
  @DisplayName("setDisabledNames(null) yields an empty list, not NPE")
  void setDisabledNamesNullIsSafe() {
    config.setDisabledNames(null);
    assertTrue(config.getDisabledNames().isEmpty());
  }

  @Test
  @DisplayName("isDisabled is true for a name present in disabledNames")
  void isDisabledTrueForListedName() {
    config.setDisabledNames(List.of("generate_image"));
    assertAll(
        () -> assertTrue(config.isDisabled("generate_image")),
        () -> assertFalse(config.isDisabled("web_search")));
  }

  // ── requiresConfirmation ─────────────────────────────────────────────────

  @Test
  @DisplayName("filterTools requires confirmation for a mutating-looking external tool")
  void mutatingToolRequiresConfirmation() {
    List<ClusterToolDefinition> result =
        config.filterTools(List.of(tool("add_comment_to_pending_review", ToolMode.MCP)));

    assertTrue(result.get(0).requiresConfirmation());
  }

  @Test
  @DisplayName("filterTools exempts read-only prefixed external tools from confirmation")
  void readOnlyToolDoesNotRequireConfirmation() {
    List<ClusterToolDefinition> result =
        config.filterTools(
            List.of(
                tool("get_weather_forecast", ToolMode.MCP),
                tool("list_issues", ToolMode.MCP),
                tool("search_code", ToolMode.MCP),
                tool("fetch_page", ToolMode.MCP)));

    assertTrue(result.stream().noneMatch(ClusterToolDefinition::requiresConfirmation));
  }

  @Test
  @DisplayName("filterTools requires confirmation for a non-read-only tool with no other overrides")
  void plainExternalToolRequiresConfirmationByDefault() {
    List<ClusterToolDefinition> result =
        config.filterTools(List.of(tool("some_other_tool", ToolMode.MCP)));

    assertTrue(result.get(0).requiresConfirmation());
  }
}
