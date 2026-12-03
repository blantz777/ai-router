package com.lantz.airouter.service;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lantz.airouter.agents.FastAgent;
import com.lantz.airouter.feedback.RequestTrace;
import com.lantz.airouter.memory.PendingToolCallStore;
import com.lantz.airouter.tools.ClusterToolDefinition;
import com.lantz.airouter.utils.ToolMode;
import com.lantz.mcp.api.ToolDefinition;
import com.lantz.mcpserver.config.McpToolProvider;
import dev.langchain4j.data.message.UserMessage;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("KeywordToolDispatcher edge cases")
class KeywordToolDispatcherMutationTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();
  private static final String CODE_ONLY = "```\ncode\n```";

  private final McpToolProvider mcpTools = mock(McpToolProvider.class);
  private final ToolCallSupport toolCalls = mock(ToolCallSupport.class);
  private final FastAgent fastAgent = mock(FastAgent.class);
  private final ConversationMemoryService memory = mock(ConversationMemoryService.class);
  private final ObjectNode args = MAPPER.createObjectNode();
  private final ArrayNode result = MAPPER.createArrayNode();

  @BeforeEach
  void setUp() throws Exception {
    when(toolCalls.buildToolArguments(any(), any(), anyString(), any())).thenReturn(args);
    when(mcpTools.dispatchToolCall(anyString(), any(), any())).thenReturn(result);
    when(fastAgent.chat(anyString(), anyString())).thenReturn("narrated");
  }

  private KeywordToolDispatcher dispatcher(final PendingToolCallStore store) {
    return new KeywordToolDispatcher(mcpTools, toolCalls, MAPPER, fastAgent, memory, store);
  }

  private static RouteDecision decision(
      final String prompt,
      final String sid,
      final String routingText,
      final String direct,
      final String context,
      final boolean stepDone) {
    return new RouteDecision(
        prompt,
        sid,
        null,
        null,
        routingText,
        prompt,
        null,
        direct,
        context,
        false,
        null,
        null,
        stepDone);
  }

  private static ToolDefinition plain(final String name) {
    return ToolDefinition.of(name, "d", List.of(), p -> false, (a, k) -> null);
  }

  private static ClusterToolDefinition held(final String name) {
    return new ClusterToolDefinition(
        name, "d", List.of(), p -> true, (a, k) -> null, false, ToolMode.MCP, "github", true);
  }

  @Test
  @DisplayName("a code-only prompt matches no tool, directly or through context")
  void codeOnlyMatchesNothing() {
    when(mcpTools.findMcpTool(anyString())).thenReturn("tool");
    final KeywordToolDispatcher d = dispatcher(null);
    assertAll(
        () -> assertNull(d.findTool(CODE_ONLY)),
        () -> assertNull(d.findToolInContext(CODE_ONLY, "s")));
  }

  @Test
  @DisplayName("without a pending store nothing is a confirmation, and the tool still runs")
  void noStore() {
    when(toolCalls.extractTextFromToolResult(result)).thenReturn("data");
    final KeywordToolDispatcher d = dispatcher(null);
    assertAll(
        () -> assertFalse(d.isConfirmationReply("yes", "s")),
        () ->
            assertEquals(
                Optional.of("narrated"),
                d.toolStep(decision("weather", "s", "weather", "w", null, false), "s", "weather")));
  }

  @Test
  @DisplayName("a scorer session or a finished tool step runs nothing")
  void skipped() throws Exception {
    final KeywordToolDispatcher d = dispatcher(null);
    assertAll(
        () ->
            assertTrue(
                d.toolStep(
                        decision("w", "x" + RouteDecision.SCORER_SUFFIX, "w", "w", null, false),
                        "s",
                        "w")
                    .isEmpty()),
        () -> assertTrue(d.toolStep(decision("w", "s", "w", "w", null, true), "s", "w").isEmpty()));
    verify(mcpTools, never()).dispatchToolCall(anyString(), any(), any());
  }

  @Test
  @DisplayName("a direct match beats the context match")
  void directBeatsContext() throws Exception {
    when(toolCalls.extractTextFromToolResult(result)).thenReturn("data");
    dispatcher(null).toolStep(decision("p", "s", "p", "direct", "context", false), "s", "p");
    verify(mcpTools).dispatchToolCall(eq("direct"), any(), any());
    verify(mcpTools, never()).dispatchToolCall(eq("context"), any(), any());
  }

  @Test
  @DisplayName(
      "a reply to a held call that neither confirms nor cancels doesn't run the context tool")
  void pendingBlocksContextTool() throws Exception {
    final PendingToolCallStore store = new PendingToolCallStore(10);
    store.put("s", "held", args);
    final Optional<String> out =
        dispatcher(store)
            .toolStep(decision("what about it", "s", "x", null, "context", false), "s", "x");
    assertTrue(out.isEmpty());
    verify(mcpTools, never()).dispatchToolCall(anyString(), any(), any());
  }

  @Test
  @DisplayName("only web_search reads its arguments from the routing text")
  void argumentsFromPrompt() throws Exception {
    when(toolCalls.extractTextFromToolResult(result)).thenReturn("data");
    dispatcher(null)
        .dispatchMcpTool(
            "weather", decision("the prompt", "s", "routing text", null, null, false), "s");
    verify(toolCalls).buildToolArguments(any(), any(), eq("weather"), eq("the prompt"));
  }

  @Test
  @DisplayName("the tool that runs is traced")
  void tracesTool() {
    when(toolCalls.extractTextFromToolResult(result)).thenReturn("data");
    RequestTrace.during(
        "kwd-trace",
        "s",
        "OPENAI",
        "m",
        () ->
            dispatcher(null)
                .dispatchMcpTool("weather", decision("p", "s", "p", null, null, false), "s"));
    assertEquals("weather", RequestTrace.find("kwd-trace").orElseThrow().tool());
  }

  @Test
  @DisplayName("an image result links its first URL")
  void firstImageUrl() {
    when(toolCalls.extractTextFromToolResult(result))
        .thenReturn("Image generated successfully\nURL: http://h/1.png\nURL: http://h/2.png");
    final String out =
        dispatcher(null)
            .dispatchMcpTool("generate_image", decision("p", "s", "p", null, null, false), "s")
            .orElseThrow();
    assertEquals("![Generated image](http://h/1.png)\n\nDownload: http://h/1.png", out);
  }

  @Test
  @DisplayName("confirmation is looked up for the named tool, not the first listed")
  void confirmationForNamedTool() throws Exception {
    when(mcpTools.toolDefinitions()).thenReturn(List.of(held("other"), plain("weather")));
    when(toolCalls.extractTextFromToolResult(result)).thenReturn("data");
    assertEquals(
        Optional.of("narrated"),
        dispatcher(null)
            .dispatchMcpTool("weather", decision("p", "s", "p", null, null, false), "s"));
  }

  @Test
  @DisplayName("context matching joins the latest user turn")
  void contextJoinsUserTurn() {
    when(memory.history("s")).thenReturn(List.of(UserMessage.from("weather in miami")));
    when(mcpTools.findMcpTool("weather in miami\nwhat about tampa")).thenReturn("w");
    assertEquals("w", dispatcher(null).findToolInContext("what about tampa", "s"));
  }

  @Test
  @DisplayName("a code-only prompt matches nothing even with a user turn in context")
  void codeOnlyWithHistory() {
    when(memory.history("s")).thenReturn(List.of(UserMessage.from("weather in miami")));
    when(mcpTools.findMcpTool(anyString())).thenReturn("w");
    assertNull(dispatcher(null).findToolInContext(CODE_ONLY, "s"));
  }

  @Test
  @DisplayName("with nothing pending, yes is no confirmation and the context tool still runs")
  void emptyStore() throws Exception {
    when(toolCalls.extractTextFromToolResult(result)).thenReturn("data");
    final KeywordToolDispatcher d = dispatcher(new PendingToolCallStore(10));
    assertFalse(d.isConfirmationReply("yes", "s"));
    assertEquals(
        Optional.of("narrated"),
        d.toolStep(decision("and tampa", "s", "x", null, "context", false), "s", "and tampa"));
    verify(mcpTools).dispatchToolCall(eq("context"), any(), any());
  }
}
