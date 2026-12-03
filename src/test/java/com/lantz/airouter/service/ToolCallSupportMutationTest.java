package com.lantz.airouter.service;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lantz.airouter.tools.MissingToolArgumentsException;
import com.lantz.mcp.api.ToolDefinition;
import com.lantz.mcp.api.ToolParameter;
import com.lantz.mcpserver.config.McpToolProvider;
import com.lantz.protocol.backend.ChatTurn;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("ToolCallSupport edge cases")
class ToolCallSupportMutationTest {

  private final ObjectMapper mapper = new ObjectMapper();
  private final ToolCallSupport toolCalls = new ToolCallSupport();

  private ToolDefinition tool(final String name, final ToolParameter... params) {
    return ToolDefinition.of(
        name, "desc", List.of(params), p -> false, (args, key) -> mapper.createArrayNode());
  }

  private ObjectNode args(final String toolName, final String prompt, final ToolDefinition... all) {
    final McpToolProvider provider = mock(McpToolProvider.class);
    when(provider.toolDefinitions()).thenReturn(List.of(all));
    return toolCalls.buildToolArguments(mapper, provider, toolName, prompt);
  }

  private String location(final String prompt) {
    return args("weather", prompt, tool("weather", new ToolParameter("location", "l")))
        .path("location")
        .asText();
  }

  @Test
  @DisplayName("only text items' text is joined")
  void onlyTextItems() throws Exception {
    final ArrayNode result =
        (ArrayNode)
            mapper.readTree(
                "[{\"type\":\"text\",\"text\":\"a\"},{\"type\":\"image\",\"text\":\"b\"}]");
    assertEquals("a", toolCalls.extractTextFromToolResult(result));
  }

  @Test
  @DisplayName("only the assistant's images are edited, never one the user pasted")
  void userImagesIgnored() {
    final List<ChatTurn> history =
        List.of(
            new ChatTurn("assistant", "![Generated image](http://h/a.png)"),
            new ChatTurn("user", "![mine](http://h/b.png)"));
    assertEquals(
        "[[EDIT_IMAGE_URL:http://h/a.png]] make that image blue",
        toolCalls.withImageEdit("make that image blue", history));
  }

  @Test
  @DisplayName("location: the last line when it has text, else the whole prompt; never blank")
  void locationLines() {
    assertAll(
        () -> assertEquals("dallas", location("weather in miami?\nwhat about dallas?")),
        () -> assertEquals("Boston\n?", location("weather in Boston\n? ")),
        () -> assertEquals("Use foo: ", location("Use foo: ")));
  }

  @Test
  @DisplayName("the tool's own definition is used, not the first one listed")
  void picksNamedTool() {
    final ObjectNode out =
        args(
            "second",
            "look it up",
            tool("first", new ToolParameter("query", "q")),
            tool("second", new ToolParameter("text", "t")));
    assertEquals("{\"text\":\"look it up\"}", out.toString());
  }

  @Test
  @DisplayName("a code-only prompt is read whole for typed parameters")
  void codeOnlyPromptForTypedParams() {
    final ObjectNode out =
        args("git", "```\nspock:master\n```", tool("git", new ToolParameter("ref", "r")));
    assertEquals("spock:master", out.path("ref").asText());
  }

  @Test
  @DisplayName("a blank value counts as missing")
  void blankIsMissing() {
    final MissingToolArgumentsException e =
        assertThrows(
            MissingToolArgumentsException.class,
            () ->
                args(
                    "fix",
                    "spock:master",
                    tool(
                        "fix",
                        new ToolParameter("ref", "r"),
                        new ToolParameter("description", "d"))));
    assertEquals(List.of("description"), e.missingParameters());
  }

  @Test
  @DisplayName("no app type mentioned is null")
  void noAppType() {
    assertNull(ToolCallSupport.extractAppType("make me something"));
  }
}
