/*
 * Copyright (C) 2026 Brian Lantz
 *
 * This program is free software: you can redistribute it and/or modify it under
 * the terms of the GNU General Public License as published by the Free Software
 * Foundation, either version 3 of the License, or (at your option) any later
 * version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY
 * WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A
 * PARTICULAR PURPOSE. See the GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License along with
 * this program. If not, see <https://www.gnu.org/licenses/>.
 */
package net.blantz.airouter.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import net.blantz.airouter.config.LogCapture;
import net.blantz.airouter.memory.PendingToolCallStore;
import net.blantz.airouter.memory.SessionMemoryStore;
import net.blantz.airouter.tools.ClusterToolDefinition;
import net.blantz.airouter.tools.MissingToolArgumentsException;
import net.blantz.airouter.utils.ToolMode;
import net.blantz.mcp.api.ToolDefinition;
import net.blantz.protocol.backend.ChatTurn;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
@DisplayName("KeywordToolDispatcher")
class KeywordToolDispatcherTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();

  private final RoutingFixture f = new RoutingFixture();

  private static ClusterToolDefinition confirmRequiredTool(String name) {
    return new ClusterToolDefinition(
        name,
        "desc",
        List.of(),
        p -> true,
        (args, key) -> null,
        false,
        ToolMode.MCP,
        "github",
        true);
  }

  /** Runs the tool step for a decision's own prompt. */
  private Optional<String> step(RouteDecision d, String sid) {
    return f.tools.toolStep(d, sid, d.prompt());
  }

  /** Stubs a tool call whose result text is {@code text}. */
  private ObjectNode toolReturns(String tool, String text) throws Exception {
    ObjectNode args = MAPPER.createObjectNode();
    ArrayNode toolResult = MAPPER.createArrayNode();
    when(f.toolCalls.buildToolArguments(any(), eq(f.mcpTools), eq(tool), any())).thenReturn(args);
    when(f.mcpTools.dispatchToolCall(eq(tool), eq(args), any())).thenReturn(toolResult);
    when(f.toolCalls.extractTextFromToolResult(toolResult)).thenReturn(text);
    return args;
  }

  /** A decision made elsewhere that already names its tools, for a prompt with no alias. */
  private static RouteDecision naming(
      String prompt, String sid, String directTool, String contextTool) {
    return new RouteDecision(
        prompt,
        sid,
        null,
        null,
        prompt,
        prompt,
        null,
        directTool,
        contextTool,
        false,
        null,
        null,
        false);
  }

  @Nested
  @DisplayName("toolStep: execution")
  class BeforeRouting {

    @Test
    @DisplayName("tool result is narrated through FastAgent with the question")
    void narratesToolResult() throws Exception {
      f.build();
      when(f.mcpTools.findMcpTool("what is the weather")).thenReturn("get_weather_forecast");
      toolReturns("get_weather_forecast", "Sunny, 25C");
      when(f.fastAgent.chat(eq("sess-tool"), contains("Sunny, 25C"))).thenReturn("It is sunny.");

      RouteDecision d = f.resolver.resolve("what is the weather", "auto", "sess-tool");
      assertEquals(Optional.of("It is sunny."), step(d, "sess-tool"));
      verify(f.fastAgent).chat(eq("sess-tool"), contains("Question: what is the weather"));
    }

    @Test
    @DisplayName("the tool that runs is recorded in the request's trace")
    void theToolThatRunsIsTraced() throws Exception {
      f.build();
      when(f.mcpTools.findMcpTool("what is the weather")).thenReturn("get_weather_forecast");
      toolReturns("get_weather_forecast", "Sunny, 25C");
      when(f.fastAgent.chat(eq("s"), anyString())).thenReturn("It is sunny.");
      String requestId = "rid-" + java.util.UUID.randomUUID();

      net.blantz.airouter.feedback.RequestTrace.during(
          requestId,
          "s",
          "OPENAI",
          "m",
          () -> step(f.resolver.resolve("what is the weather", null, "s"), "s"));

      assertEquals(
          "get_weather_forecast",
          net.blantz.airouter.feedback.RequestTrace.find(requestId).orElseThrow().tool());
    }

    @Test
    @DisplayName("a tool other than web_search reads its arguments from the prompt as typed")
    void argumentsComeFromThePromptAsTyped() throws Exception {
      f.store(new SessionMemoryStore(30)).build();
      f.memory.useClientHistory(
          "s",
          List.of(
              new ChatTurn("user", "What is the weather in Miami?"),
              new ChatTurn("assistant", "Hot.")));
      String prompt = "Will it rain there tomorrow?";
      when(f.mcpTools.findMcpTool(prompt)).thenReturn("get_weather_forecast");
      ObjectNode args = MAPPER.createObjectNode();
      ArrayNode toolResult = MAPPER.createArrayNode();
      // Only the typed prompt gets arguments: the joined follow-up text would get none.
      when(f.toolCalls.buildToolArguments(
              any(), eq(f.mcpTools), eq("get_weather_forecast"), eq(prompt)))
          .thenReturn(args);
      when(f.mcpTools.dispatchToolCall("get_weather_forecast", args, "s")).thenReturn(toolResult);
      when(f.toolCalls.extractTextFromToolResult(toolResult)).thenReturn("Rain");
      when(f.fastAgent.chat(eq("s"), contains("Rain"))).thenReturn("Yes, rain.");

      RouteDecision d = f.resolver.resolve(prompt, null, "s");
      assertAll(
          () -> assertTrue(d.isJoined(), "routed with the previous question"),
          () -> assertEquals(Optional.of("Yes, rain."), step(d, "s")));
    }

    @Test
    @DisplayName("a prompt naming a tool and matching another through context runs the named one")
    void aDirectMatchBeatsTheContextMatch() throws Exception {
      f.build();
      toolReturns("direct", "data");
      when(f.fastAgent.chat(eq("s"), anyString())).thenReturn("narrated");

      assertEquals(Optional.of("narrated"), step(naming("p", "s", "direct", "context"), "s"));
      verify(f.mcpTools).dispatchToolCall(eq("direct"), any(), any());
      verify(f.mcpTools, never()).dispatchToolCall(eq("context"), any(), any());
    }

    @Test
    @DisplayName("image tool result renders inline via a Markdown image tag plus a download link")
    void imageToolResultReturnsUrl() throws Exception {
      f.build();
      when(f.mcpTools.findMcpTool(anyString())).thenReturn("generate_image");
      // Two pictures came back: the answer shows and links the first.
      toolReturns(
          "generate_image",
          "Image generated successfully\nURL: http://host/img.png\nURL: http://host/2.png");

      String result = step(f.resolver.resolve("draw a cat", "auto", "img"), "img").get();
      assertAll(
          () ->
              assertEquals(
                  "![Generated image](http://host/img.png)\n\nDownload: http://host/img.png",
                  result),
          () -> verifyNoInteractions(f.fastAgent));
    }

    @Test
    @DisplayName("an image result's caption becomes the image's alt text")
    void imageCaptionIsAltText() throws Exception {
      f.build();
      when(f.mcpTools.findMcpTool(anyString())).thenReturn("generate_image");
      toolReturns(
          "generate_image",
          "Image generated successfully.\nURL: http://host/img.png\nCaption: A cat (tabby) on a mat.");

      String result = step(f.resolver.resolve("draw a cat", "auto", "img"), "img").get();
      assertTrue(result.startsWith("![A cat (tabby) on a mat.](http://host/img.png)"), result);
    }

    @Test
    @DisplayName("image tool result without URL line returns raw tool text")
    void imageToolResultWithoutUrl() throws Exception {
      f.build();
      when(f.mcpTools.findMcpTool(anyString())).thenReturn("generate_image");
      toolReturns("generate_image", "Image generated successfully (no url here)\nother line");

      assertEquals(
          "Image generated successfully (no url here)\nother line",
          step(f.resolver.resolve("draw a dog", "auto", "i2"), "i2").get());
    }

    @Test
    @DisplayName("a failed narration returns the raw tool text")
    void narrationFailureReturnsRawText() throws Exception {
      f.build();
      when(f.mcpTools.findMcpTool("weather")).thenReturn("get_weather_forecast");
      toolReturns("get_weather_forecast", "Sunny, 25C");
      when(f.fastAgent.chat(anyString(), anyString())).thenThrow(new RuntimeException("down"));

      assertEquals(Optional.of("Sunny, 25C"), step(f.resolver.resolve("weather", null, "s"), "s"));
    }

    @Test
    @DisplayName("tool dispatch failure returns empty so routing continues")
    void toolFailureIsEmpty() throws Exception {
      f.build();
      when(f.mcpTools.findMcpTool(anyString())).thenReturn("get_weather_forecast");
      when(f.toolCalls.buildToolArguments(any(), any(), any(), any()))
          .thenReturn(MAPPER.createObjectNode());
      when(f.mcpTools.dispatchToolCall(any(), any(), any()))
          .thenThrow(new RuntimeException("tool boom"));

      assertTrue(step(f.resolver.resolve("weather please", "auto", "s"), "s").isEmpty());
    }

    @Test
    @DisplayName("no tool match and no pending call → empty")
    void noMatch() throws Exception {
      f.build();
      assertTrue(step(f.resolver.resolve("hello there", "fast", "s"), "s").isEmpty());
      verify(f.mcpTools, never()).dispatchToolCall(any(), any(), any());
    }

    @Test
    @DisplayName("no context tool: nothing is logged as matched through the context")
    void noContextMatchIsNotLogged() {
      f.build();
      try (LogCapture log = new LogCapture(KeywordToolDispatcher.class)) {
        assertTrue(step(naming("hello there", "s", null, null), "s").isEmpty());
        assertTrue(log.lines().stream().noneMatch(l -> l.contains("matched via context")));
      }
    }

    @Test
    @DisplayName("a decision past its tool step runs nothing: no pending consume, no tool")
    void skippedAfterToolStep() throws Exception {
      PendingToolCallStore pending = new PendingToolCallStore(10);
      f.pending(pending).build();
      pending.put("s", "add_comment", MAPPER.createObjectNode());
      when(f.mcpTools.findMcpTool("yes")).thenReturn("get_weather_forecast");

      RouteDecision done = f.resolver.resolve("yes", null, "s").afterToolStep();
      assertAll(
          () -> assertTrue(done.toolStepDone()),
          () -> assertSame(done, done.afterToolStep()),
          () -> assertTrue(step(done, "s").isEmpty()),
          () -> assertTrue(pending.hasPending("s")),
          () -> verify(f.mcpTools, never()).dispatchToolCall(any(), any(), any()));
    }

    @Test
    @DisplayName("scorer session skips MCP tool detection")
    void scorerSessionSkipsTool() {
      f.build();
      RouteDecision d = f.resolver.resolve("rate this 1-10", "auto", "sess-1:scorer");
      assertAll(
          () -> assertTrue(step(d, "sess-1:scorer").isEmpty()),
          () -> verify(f.mcpTools, never()).findMcpTool(anyString()));
    }

    @Test
    @DisplayName("a scorer session runs no tool even when its decision names one")
    void aScorerSessionRunsNoTool() throws Exception {
      f.build();
      String scorer = "sess-1" + RouteDecision.SCORER_SUFFIX;
      assertTrue(step(naming("weather", scorer, "get_weather_forecast", null), "sess-1").isEmpty());
      verify(f.mcpTools, never()).dispatchToolCall(anyString(), any(), any());
    }
  }

  @Nested
  @DisplayName("confirmation flow")
  class ConfirmationFlow {

    @Test
    @DisplayName(
        "tool flagged requiresConfirmation is held, not executed, and asks for confirmation")
    void holdsConfirmationRequiredTool() throws Exception {
      PendingToolCallStore pending = new PendingToolCallStore(10);
      f.pending(pending).build();
      ObjectNode args = MAPPER.createObjectNode().put("body", "nice PR!");
      when(f.mcpTools.findMcpTool(anyString())).thenReturn("add_comment_to_pending_review");
      when(f.mcpTools.toolDefinitions())
          .thenReturn(List.of(confirmRequiredTool("add_comment_to_pending_review")));
      when(f.toolCalls.buildToolArguments(any(), any(), eq("add_comment_to_pending_review"), any()))
          .thenReturn(args);

      String result =
          step(f.resolver.resolve("please comment on the PR", "auto", "sc"), "sc").get();

      assertAll(
          () -> assertTrue(result.contains("add_comment_to_pending_review")),
          () -> assertTrue(result.toLowerCase(Locale.ROOT).contains("yes")),
          () -> assertTrue(pending.hasPending("sc")),
          () -> verify(f.mcpTools, never()).dispatchToolCall(any(), any(), any()));
    }

    @Test
    @DisplayName("affirmative reply in the next turn executes the held tool with the original args")
    void affirmativeReplyExecutesHeldTool() throws Exception {
      PendingToolCallStore store = new PendingToolCallStore(10);
      f.pending(store).build();
      ObjectNode args = MAPPER.createObjectNode().put("body", "nice PR!");
      store.put("sc2", "add_comment_to_pending_review", args);
      ArrayNode toolResult = MAPPER.createArrayNode();
      when(f.mcpTools.dispatchToolCall("add_comment_to_pending_review", args, "sc2"))
          .thenReturn(toolResult);
      when(f.toolCalls.extractTextFromToolResult(toolResult)).thenReturn("Comment posted.");
      when(f.fastAgent.chat(eq("sc2"), contains("Comment posted."))).thenReturn("Done!");

      RouteDecision d = f.resolver.resolve("Yes!", "auto", "sc2");
      assertAll(
          () -> assertTrue(d.confirmationReply()),
          () -> assertEquals(Optional.of("Done!"), step(d, "sc2")),
          () -> assertTrue(store.consume("sc2").isEmpty()));
    }

    @Test
    @DisplayName("a confirmed tool that fails reports the failure")
    void confirmedToolFailure() throws Exception {
      PendingToolCallStore store = new PendingToolCallStore(10);
      f.pending(store).build();
      store.put("sc4", "add_comment", MAPPER.createObjectNode());
      when(f.mcpTools.dispatchToolCall(eq("add_comment"), any(), eq("sc4")))
          .thenThrow(new RuntimeException("403"));

      assertEquals(
          Optional.of("Sorry, running 'add_comment' failed: 403"),
          step(f.resolver.resolve("ok", null, "sc4"), "sc4"));
    }

    @Test
    @DisplayName("non-affirmative reply cancels the held tool")
    void nonAffirmativeReplyCancels() throws Exception {
      PendingToolCallStore store = new PendingToolCallStore(10);
      f.pending(store).build();
      store.put("sc3", "add_comment_to_pending_review", MAPPER.createObjectNode());

      RouteDecision d = f.resolver.resolve("actually never mind", "auto", "sc3");
      assertAll(
          () -> assertFalse(d.confirmationReply()),
          () -> assertTrue(step(d, "sc3").isEmpty()),
          () -> verify(f.mcpTools, never()).dispatchToolCall(any(), any(), any()),
          () -> assertTrue(store.consume("sc3").isEmpty()));
    }

    @Test
    @DisplayName("a cancelling reply doesn't re-match the cancelled tool through the prior turn")
    void cancelDoesNotRematchViaContext() throws Exception {
      SessionMemoryStore memoryStore = new SessionMemoryStore(30);
      PendingToolCallStore store = new PendingToolCallStore(10);
      f.store(memoryStore).pending(store).build();
      f.memory.recordToMemory("generate the code with a plan", "held", "sc4");
      when(f.mcpTools.findMcpTool("not that one")).thenReturn(null);
      when(f.mcpTools.findMcpTool("generate the code with a plan\nnot that one"))
          .thenReturn("generate_with_plan");
      store.put("sc4", "generate_with_plan", MAPPER.createObjectNode());

      RouteDecision d = f.resolver.resolve("not that one", "auto", "sc4");
      assertAll(
          () -> assertEquals("generate_with_plan", d.contextTool()),
          () -> assertTrue(step(d, "sc4").isEmpty()),
          () -> verify(f.mcpTools, never()).dispatchToolCall(any(), any(), any()),
          () -> assertFalse(store.hasPending("sc4")));
    }

    @Test
    @DisplayName("a bare no cancels the held tool with a short note, recorded to memory")
    void bareNoAnswersCancelled() throws Exception {
      PendingToolCallStore store = new PendingToolCallStore(10);
      f.pending(store).build();
      store.put("sc5", "generate_with_plan", MAPPER.createObjectNode());

      RouteDecision d = f.resolver.resolve("Never mind.", "auto", "sc5");
      assertAll(
          () -> assertTrue(d.confirmationReply()),
          () ->
              assertEquals(
                  Optional.of("OK, cancelled — I won't run 'generate_with_plan'."), step(d, "sc5")),
          () -> verify(f.mcpTools, never()).dispatchToolCall(any(), any(), any()),
          () -> assertFalse(store.hasPending("sc5")));
    }

    @Test
    @DisplayName("missing required arguments returns a clarifying message instead of dispatching")
    void missingArgumentsReturnsClarification() {
      f.build();
      when(f.mcpTools.findMcpTool(anyString())).thenReturn("add_comment_to_pending_review");
      when(f.toolCalls.buildToolArguments(any(), any(), eq("add_comment_to_pending_review"), any()))
          .thenThrow(
              new MissingToolArgumentsException(
                  "add_comment_to_pending_review", List.of("owner", "repo")));

      String result = step(f.resolver.resolve("comment on the PR", "auto", "m"), "m").get();

      assertAll(
          () -> assertTrue(result.contains("owner")),
          () -> assertTrue(result.contains("repo")),
          () -> verifyNoInteractions(f.fastAgent));
    }

    @Test
    @DisplayName("confirmation-required tool still returns a prompt when no store is wired")
    void confirmationWorksWithoutStoreWired() {
      f.build();
      when(f.mcpTools.findMcpTool(anyString())).thenReturn("add_comment_to_pending_review");
      when(f.mcpTools.toolDefinitions())
          .thenReturn(List.of(confirmRequiredTool("add_comment_to_pending_review")));
      when(f.toolCalls.buildToolArguments(any(), any(), eq("add_comment_to_pending_review"), any()))
          .thenReturn(MAPPER.createObjectNode());

      RouteDecision d = f.resolver.resolve("comment on the PR", "auto", "ns");
      assertAll(
          () -> assertFalse(d.confirmationReply()),
          () -> assertTrue(step(d, "ns").get().contains("add_comment_to_pending_review")));
    }

    @Test
    @DisplayName("with no pending store, or nothing held, a yes confirms nothing")
    void aYesWithNothingHeldConfirmsNothing() {
      f.build();
      RoutingFixture withStore = new RoutingFixture().pending(new PendingToolCallStore(10));
      withStore.build();
      assertAll(
          () -> assertFalse(f.tools.isConfirmationReply("yes", "s")),
          () -> assertFalse(withStore.tools.isConfirmationReply("yes", "s")));
    }

    @Test
    @DisplayName("with nothing held, a tool matched through the previous turn still runs")
    void nothingHeldLeavesTheContextMatchAlone() throws Exception {
      f.pending(new PendingToolCallStore(10)).build();
      toolReturns("context", "data");
      when(f.fastAgent.chat(eq("s"), anyString())).thenReturn("narrated");

      assertEquals(Optional.of("narrated"), step(naming("and tampa", "s", null, "context"), "s"));
      verify(f.mcpTools).dispatchToolCall(eq("context"), any(), any());
    }

    @Test
    @DisplayName("a tool that is not a ClusterToolDefinition, or not flagged, runs without asking")
    void unflaggedToolsRun() throws Exception {
      f.build();
      ToolDefinition plain =
          ToolDefinition.of("get_weather_forecast", "d", List.of(), p -> true, (a, k) -> null);
      ClusterToolDefinition unflagged =
          new ClusterToolDefinition(
              "web_search", "d", List.of(), p -> true, (a, k) -> null, false, ToolMode.MCP, "x");
      // Another tool that does ask, listed first: it is the named tool's own flag that counts.
      when(f.mcpTools.toolDefinitions())
          .thenReturn(List.of(confirmRequiredTool("add_comment"), unflagged, plain));
      when(f.mcpTools.findMcpTool("weather")).thenReturn("get_weather_forecast");
      toolReturns("get_weather_forecast", "Image generated successfully\nURL: u");

      assertEquals(
          Optional.of("![Generated image](u)\n\nDownload: u"),
          step(f.resolver.resolve("weather", null, "s"), "s"));
    }

    @Test
    @DisplayName("isAffirmativeReply accepts yes-like replies only")
    void affirmativeReplies() {
      assertAll(
          () -> assertTrue(KeywordToolDispatcher.isAffirmativeReply(" Go ahead. ")),
          () -> assertTrue(KeywordToolDispatcher.isAffirmativeReply("OK!!")),
          () -> assertFalse(KeywordToolDispatcher.isAffirmativeReply("yes but later")),
          () -> assertFalse(KeywordToolDispatcher.isAffirmativeReply(null)));
    }

    @Test
    @DisplayName("isNegativeReply accepts bare no-like replies only")
    void negativeReplies() {
      assertAll(
          () -> assertTrue(KeywordToolDispatcher.isNegativeReply(" No. ")),
          () -> assertTrue(KeywordToolDispatcher.isNegativeReply("Don\u2019t!")),
          () -> assertTrue(KeywordToolDispatcher.isNegativeReply("never mind")),
          () -> assertFalse(KeywordToolDispatcher.isNegativeReply("no, what's the weather?")),
          () -> assertFalse(KeywordToolDispatcher.isNegativeReply("yes")),
          () -> assertFalse(KeywordToolDispatcher.isNegativeReply(null)));
    }
  }

  @Nested
  @DisplayName("toolStep: context match, memory and once-only")
  class ConfirmationOrToolResult {

    @Test
    @DisplayName("an attached file's words don't pick a tool; only the typed words are matched")
    void attachedCodeIsNotMatched() {
      SessionMemoryStore store = new SessionMemoryStore(30);
      store.updateMessages("s", List.of(UserMessage.from("weather in miami")));
      f.store(store).build();
      final String prompt =
          "What files are imported?\n\n```java A.java\n/** Creates the app. */\nclass A {}\n```";
      // Any text that reached the matcher would find a tool, except the typed question.
      when(f.mcpTools.findMcpTool(anyString())).thenReturn("tool");
      when(f.mcpTools.findMcpTool("What files are imported?")).thenReturn(null);
      assertAll(
          () -> assertNull(f.tools.findTool(prompt)),
          () -> assertNull(f.tools.findTool("```java A.java\nclass A {}\n```")),
          () -> assertNull(f.tools.findToolInContext("```x\ny\n```", "s")),
          () -> assertNull(f.tools.findToolInContext("```x\ny\n```", "no-history")),
          () -> verify(f.mcpTools).findMcpTool("What files are imported?"),
          () -> verify(f.mcpTools, never()).findMcpTool(contains("Creates")));
    }

    @Test
    @DisplayName("follow-up prompt matched via prior user turn in history, recorded to memory")
    void contextMatchViaPriorUserTurn() throws Exception {
      SessionMemoryStore store = new SessionMemoryStore(30);
      store.updateMessages(
          "sess-ctx",
          List.of(
              UserMessage.from("what is the weather in new york?"),
              AiMessage.from("# Weather for New York...")));
      f.store(store).build();
      when(f.mcpTools.findMcpTool("what about in Tampa?")).thenReturn(null);
      when(f.mcpTools.findMcpTool("what is the weather in new york?\nwhat about in Tampa?"))
          .thenReturn("get_weather_forecast");
      toolReturns("get_weather_forecast", "Tampa weather data");
      when(f.fastAgent.chat(eq("sess-ctx"), anyString())).thenReturn("It is sunny in Tampa.");

      RouteDecision d = f.resolver.resolve("what about in Tampa?", null, "sess-ctx");
      assertEquals(
          Optional.of("It is sunny in Tampa."),
          f.tools.toolStep(d, "sess-ctx", "what about in Tampa?"));
      assertEquals(4, store.getMessages("sess-ctx").size());
    }

    @Test
    @DisplayName("only the most recent user turn is tried for a context match")
    void onlyLatestUserTurn() {
      SessionMemoryStore store = new SessionMemoryStore(30);
      store.updateMessages(
          "s",
          List.of(
              UserMessage.from("weather in Boston?"),
              UserMessage.from("thanks"),
              AiMessage.from("You're welcome.")));
      f.store(store).build();
      when(f.mcpTools.findMcpTool("and Tampa?")).thenReturn(null);
      when(f.mcpTools.findMcpTool("thanks\nand Tampa?")).thenReturn(null);

      assertNull(f.tools.findToolInContext("and Tampa?", "s"));
      verify(f.mcpTools, never()).findMcpTool("weather in Boston?\nand Tampa?");
    }

    @Test
    @DisplayName("no context match when session store is null or the history is empty")
    void noContextMatchWithoutHistory() {
      f.build();
      assertNull(f.tools.findToolInContext("what about Tampa?", "none"));
      RoutingFixture withStore = new RoutingFixture().store(new SessionMemoryStore(30));
      withStore.build();
      assertNull(withStore.tools.findToolInContext("what about Tampa?", "empty"));
    }

    @Test
    @DisplayName("a confirmed pending call answers and is recorded to memory")
    void confirmationRecorded() throws Exception {
      SessionMemoryStore memoryStore = new SessionMemoryStore(30);
      PendingToolCallStore pending = new PendingToolCallStore(10);
      f.store(memoryStore).pending(pending).build();
      pending.put("s", "add_comment", MAPPER.createObjectNode());
      ArrayNode toolResult = MAPPER.createArrayNode();
      when(f.mcpTools.dispatchToolCall(eq("add_comment"), any(), eq("s"))).thenReturn(toolResult);
      when(f.toolCalls.extractTextFromToolResult(toolResult)).thenReturn("posted");
      when(f.fastAgent.chat(eq("s"), anyString())).thenReturn("Posted it.");

      assertEquals(
          Optional.of("Posted it."),
          f.tools.toolStep(f.resolver.resolve("yes", null, "s"), "s", "yes"));
      assertEquals(2, memoryStore.getMessages("s").size());
    }

    @Test
    @DisplayName("a follow-up web search searches with the previous question")
    void followUpWebSearchUsesPreviousQuestion() throws Exception {
      f.store(new SessionMemoryStore(30)).build();
      f.memory.useClientHistory(
          "hist-ws",
          List.of(
              new ChatTurn("user", "What is the Kessel Run?"),
              new ChatTurn("assistant", "A hyperspace route.")));
      String prompt = "Who is famous for completing it?";
      String joined = "What is the Kessel Run?\n" + prompt;
      ObjectNode args = MAPPER.createObjectNode();
      ArrayNode toolResult = MAPPER.createArrayNode();
      when(f.mcpTools.findMcpTool(prompt)).thenReturn("web_search");
      when(f.toolCalls.buildToolArguments(any(), eq(f.mcpTools), eq("web_search"), eq(joined)))
          .thenReturn(args);
      when(f.mcpTools.dispatchToolCall("web_search", args, "hist-ws")).thenReturn(toolResult);
      when(f.toolCalls.extractTextFromToolResult(toolResult)).thenReturn("Han Solo");
      when(f.fastAgent.chat(eq("hist-ws"), contains("Han Solo"))).thenReturn("Han Solo did.");

      assertEquals(
          Optional.of("Han Solo did."),
          f.tools.toolStep(f.resolver.resolve(prompt, null, "hist-ws"), "hist-ws", prompt));
    }

    @Test
    @DisplayName("a failing tool is not recorded and leaves routing to the agent")
    void failingToolEmpty() throws Exception {
      SessionMemoryStore store = new SessionMemoryStore(30);
      f.store(store).build();
      when(f.mcpTools.findMcpTool("weather")).thenReturn("get_weather_forecast");
      when(f.toolCalls.buildToolArguments(any(), any(), any(), any()))
          .thenReturn(MAPPER.createObjectNode());
      when(f.mcpTools.dispatchToolCall(any(), any(), any())).thenThrow(new RuntimeException("x"));

      assertTrue(
          f.tools.toolStep(f.resolver.resolve("weather", null, "s"), "s", "weather").isEmpty());
      assertTrue(store.getMessages("s").isEmpty());
    }
  }
}
