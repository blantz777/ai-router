package com.lantz.airouter.tools;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.lantz.airouter.utils.ToolMode;
import com.lantz.mcp.api.ToolDefinition;
import com.lantz.mcp.api.ToolExecutor;
import com.lantz.mcp.api.ToolParameter;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.function.Predicate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationContext;

class ListToolsRunnerTest {

  private ClusterMcpTools clusterMcpTools;
  private ApplicationContext applicationContext;
  private ByteArrayOutputStream captured;
  private PrintStream out;
  private boolean exitCalled;

  @BeforeEach
  void setUp() {
    clusterMcpTools = mock(ClusterMcpTools.class);
    applicationContext = mock(ApplicationContext.class);
    captured = new ByteArrayOutputStream();
    out = new PrintStream(captured, false, StandardCharsets.UTF_8);
    exitCalled = false;
  }

  private ListToolsRunner runner() {
    return new ListToolsRunner(clusterMcpTools, applicationContext, out) {
      @Override
      protected void exit() {
        exitCalled = true;
      }
    };
  }

  private static ClusterToolDefinition clusterTool(
      final String name, final ToolMode usage, final String description, final String source) {
    return new ClusterToolDefinition(
        name,
        description,
        List.of(new ToolParameter("p", "desc")),
        Predicate.not(String::isEmpty),
        (ToolExecutor) (args, key) -> null,
        false,
        usage,
        source);
  }

  private static ToolDefinition baseTool(
      final String name, final String description, final String source) {
    return ToolDefinition.of(
        name, description, List.of(), Predicate.not(String::isEmpty), (args, key) -> null, source);
  }

  @Test
  @DisplayName("tools are printed grouped by source with name, usage, and description")
  void printsToolsGroupedBySource() throws Exception {
    when(clusterMcpTools.toolDefinitions())
        .thenReturn(
            List.of(
                clusterTool("web_search", ToolMode.BOTH, "Search the web", "internal"),
                clusterTool("generate_image", ToolMode.MCP, "Generate an image", "internal"),
                clusterTool("get_weather_forecast", ToolMode.MCP, "Get the weather", "mcpsample")));

    runner().run(new String[0]);

    final String output = captured.toString(StandardCharsets.UTF_8);
    assertTrue(output.contains("Source: internal"), "expected internal source header");
    assertTrue(output.contains("Source: mcpsample"), "expected mcpsample source header");
    assertTrue(output.contains("web_search"), "expected web_search tool");
    assertTrue(output.contains("BOTH"), "expected BOTH usage for web_search");
    assertTrue(output.contains("generate_image"), "expected generate_image tool");
    assertTrue(output.contains("get_weather_forecast"), "expected get_weather_forecast tool");
    assertTrue(output.contains("Get the weather"), "expected weather description");
  }

  @Test
  @DisplayName("sources are printed in alphabetical order")
  void sourcesInAlphabeticalOrder() throws Exception {
    when(clusterMcpTools.toolDefinitions())
        .thenReturn(
            List.of(
                clusterTool("tool_z", ToolMode.MCP, "Z tool", "zzz-source"),
                clusterTool("tool_a", ToolMode.MCP, "A tool", "aaa-source")));

    runner().run(new String[0]);

    final String output = captured.toString(StandardCharsets.UTF_8);
    final int aIdx = output.indexOf("Source: aaa-source");
    final int zIdx = output.indexOf("Source: zzz-source");
    assertTrue(aIdx >= 0 && zIdx >= 0 && aIdx < zIdx, "aaa-source should appear before zzz-source");
  }

  @Test
  @DisplayName(
      "plain ToolDefinition (not ClusterToolDefinition) shows MCP as usage; a source's tools end"
          + " with a blank line")
  void baseToolDefinitionShowsMcpUsage() throws Exception {
    when(clusterMcpTools.toolDefinitions())
        .thenReturn(List.of(baseTool("plain_tool", "A plain tool", "external")));

    runner().run(new String[0]);

    final String nl = System.lineSeparator();
    assertEquals(
        "Source: external"
            + nl
            + String.format("    %-30s [%-4s]%n  %s%n%n", "plain_tool", "MCP", "A plain tool")
            + nl,
        captured.toString(StandardCharsets.UTF_8));
  }

  @Test
  @DisplayName("exit() is called after printing")
  void exitCalledAfterPrinting() throws Exception {
    when(clusterMcpTools.toolDefinitions()).thenReturn(List.of());

    runner().run(new String[0]);

    assertTrue(exitCalled, "exit() should be called after printing");
  }

  @Test
  @DisplayName("empty tool list prints nothing but still calls exit")
  void emptyToolListCallsExit() throws Exception {
    when(clusterMcpTools.toolDefinitions()).thenReturn(List.of());

    runner().run(new String[0]);

    assertEquals("", captured.toString(StandardCharsets.UTF_8));
    assertTrue(exitCalled);
  }
}
