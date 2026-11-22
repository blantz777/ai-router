package com.lantz.airouter.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lantz.airouter.tools.MissingToolArgumentsException;
import com.lantz.mcp.api.ToolDefinition;
import com.lantz.mcpserver.config.McpToolProvider;
import com.lantz.protocol.backend.ChatEvent;
import com.lantz.protocol.backend.ChatRequest;
import com.lantz.protocol.backend.ChatSink;
import java.util.List;
import java.util.function.UnaryOperator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * The router's side of client-executed tools (Claude Code): turning a tool request into a {@code
 * tool_use} for the client to run, and answering the {@code tool_result} the client sends back.
 *
 * <p>The local agents can't emit tool calls, so a prompt that names a tool by keyword (or a slash
 * command) gets a synthetic {@link ChatEvent.ToolUse} with arguments read from the prompt, and
 * Claude Code calls {@code POST /mcp tools/call} itself. Its result comes back on the next request:
 * a tool whose {@link ToolDefinition#needsNarration()} is set (the weather report) is presented by
 * the fast model, any other result is returned verbatim.
 */
@Component
public class ClientToolResponder {

  private static final Logger log = LoggerFactory.getLogger(ClientToolResponder.class);

  private final McpToolProvider mcpTools;
  private final ToolCallSupport toolCalls;
  private final FastStreamService fastStream;
  private final ObjectMapper mapper;

  /**
   * Creates the responder.
   *
   * @param mcpTools the tool catalogue (names, narration flags, the server name clients know)
   * @param toolCalls argument extraction and the narration prompt
   * @param fastStream streams narration on a streaming request
   * @param mapper JSON mapper
   */
  public ClientToolResponder(
      final McpToolProvider mcpTools,
      final ToolCallSupport toolCalls,
      final FastStreamService fastStream,
      final ObjectMapper mapper) {
    this.mcpTools = mcpTools;
    this.toolCalls = toolCalls;
    this.fastStream = fastStream;
    this.mapper = mapper;
  }

  /**
   * Asks the client to run {@code tool}, named as the client knows it ({@code
   * mcp__<server>__<tool>}), with arguments read from the prompt. A tool with required arguments
   * the prompt doesn't supply is answered with a message saying what's missing instead.
   *
   * @param tool the bare tool name
   * @param prompt the prompt to read arguments from
   * @param sink receives the tool call (or the message)
   */
  public void requestToolUse(final String tool, final String prompt, final ChatSink sink) {
    final ObjectNode args;
    try {
      args = toolCalls.buildToolArguments(mapper, mcpTools, tool, prompt);
    } catch (MissingToolArgumentsException e) {
      sink.text(
          "This looks like a request to use the '"
              + tool
              + "' tool, but I'm missing required information: "
              + String.join(", ", e.missingParameters())
              + ". Please include those details and I'll try again.");
      return;
    }
    final String qualified = "mcp__" + mcpTools.mcpServerName() + "__" + tool;
    log.info("ClientTools: tool_use '{}' args={}", qualified, args);
    sink.accept(new ChatEvent.ToolUse(qualified, args));
  }

  /**
   * Answers a client tool result: narrated by the fast model when the tool asks for it (streamed
   * live on a streaming request, else through {@code dispatch}), verbatim otherwise.
   *
   * @param request the request carrying {@link ChatRequest#toolResult()}
   * @param dispatch answers the narration prompt on a non-streaming request
   * @param sink receives the answer
   */
  public void answerToolResult(
      final ChatRequest request, final UnaryOperator<String> dispatch, final ChatSink sink) {
    final ChatRequest.ToolResult result = request.toolResult();
    if (!needsNarration(result.toolName())) {
      log.info("ClientTools: tool_result for '{}' — passing through verbatim", result.toolName());
      sink.text(result.text());
      return;
    }
    final String narration =
        ToolCallSupport.toolResultNarrationPrompt(result.question(), result.text());
    log.info("ClientTools: tool_result for '{}' — narrating", result.toolName());
    if (request.stream()) {
      final int tokens = fastStream.stream(null, List.of(), narration, List.of(), null, sink::text);
      sink.accept(new ChatEvent.Done(tokens));
    } else {
      sink.text(dispatch.apply(narration));
    }
  }

  private boolean needsNarration(final String toolName) {
    return toolName != null
        && mcpTools.toolDefinitions().stream()
            .filter(t -> t.name().equals(toolName))
            .findFirst()
            .map(ToolDefinition::needsNarration)
            .orElse(false);
  }
}
