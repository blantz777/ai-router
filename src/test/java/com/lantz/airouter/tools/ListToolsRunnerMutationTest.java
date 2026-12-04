package com.lantz.airouter.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationContext;

@DisplayName("ListToolsRunner")
class ListToolsRunnerMutationTest {

  @Test
  @DisplayName("each source's tools end with a blank line")
  void layout() {
    final ClusterMcpTools tools = mock(ClusterMcpTools.class);
    when(tools.toolDefinitions())
        .thenReturn(
            List.of(
                com.lantz.mcp.api.ToolDefinition.of(
                    "t", "d", List.of(), s -> true, (args, key) -> null, "src")));
    final ByteArrayOutputStream captured = new ByteArrayOutputStream();
    new ListToolsRunner(
        tools,
        mock(ApplicationContext.class),
        new PrintStream(captured, false, StandardCharsets.UTF_8)) {
      @Override
      protected void exit() {}
    }.run(new String[0]);
    final String nl = System.lineSeparator();
    assertEquals(
        "Source: src" + nl + String.format("    %-30s [%-4s]%n  %s%n%n", "t", "MCP", "d") + nl,
        captured.toString(StandardCharsets.UTF_8));
  }
}
