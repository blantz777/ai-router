package com.lantz.airouter.service;

import static com.lantz.airouter.service.RoutingFixture.ollamaBackend;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lantz.airouter.TestTokenStream;
import com.lantz.airouter.memory.SessionMemoryStore;
import com.lantz.airouter.utils.ProgressContext;
import com.lantz.mcp.api.ToolDefinition;
import com.lantz.mcp.api.ToolParameter;
import com.lantz.protocol.backend.ChatEvent;
import com.lantz.protocol.backend.ChatRequest;
import com.lantz.protocol.backend.ChatTurn;
import com.lantz.protocol.backend.ModelInfo;
import com.lantz.protocol.backend.Protocol;
import dev.langchain4j.data.message.ChatMessage;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * {@link ClusterService#chat}, the router's {@code ChatBackend}: the one flow every protocol's
 * requests take, over {@link RoutingFixture}'s real routing classes.
 */
@DisplayName("ClusterService.chat")
class ClusterServiceChatTest {

  private final RoutingFixture f = new RoutingFixture();
  private final List<ChatEvent> events = new ArrayList<>();

  private ChatRequest.Builder request(final Protocol protocol, final String prompt) {
    return ChatRequest.builder(protocol, prompt).sessionId("s");
  }

  private void chat(final ClusterService service, final ChatRequest request) {
    service.chat(request, events::add);
  }

  private List<String> texts() {
    return events.stream()
        .filter(ChatEvent.Text.class::isInstance)
        .map(e -> ((ChatEvent.Text) e).text())
        .toList();
  }

  /** Stubs the live fast stream to hand over {@code tokens}. */
  @SuppressWarnings("unchecked")
  private void fastStreams(final String... tokens) {
    when(f.fastStream.stream(any(), anyList(), anyString(), anyList(), any(), any(Consumer.class)))
        .thenAnswer(
            inv -> {
              final Consumer<String> onToken = inv.getArgument(5);
              ProgressContext.get().accept("working");
              for (final String t : tokens) onToken.accept(t);
              return tokens.length;
            });
  }

  @Nested
  @DisplayName("non-streaming")
  class NonStreaming {

    @Test
    @DisplayName("dispatches and answers in one piece")
    void dispatches() {
      final ClusterService service = f.build();
      when(f.fastAgent.chat("s", "hello")).thenReturn("Hi!");
      chat(service, request(Protocol.OPENAI, "hello").build());
      assertEquals(List.of(new ChatEvent.Text("Hi!"), new ChatEvent.Done(null, null)), events);
    }

    @Test
    @DisplayName("reports the tokens its model calls used")
    void reportsTokens() {
      final ClusterService service = f.build();
      when(f.fastAgent.chat("s", "hello"))
          .thenAnswer(
              inv -> {
                final java.lang.reflect.Method add =
                    com.lantz.airouter.config.RequestTokens.class.getDeclaredMethod(
                        "add", Integer.class, Integer.class);
                add.setAccessible(true);
                add.invoke(null, 120, 8);
                return "Hi!";
              });
      chat(service, request(Protocol.OPENAI, "hello").build());
      assertEquals(new ChatEvent.Done(8, 120), events.get(events.size() - 1));
    }

    @Test
    @DisplayName("metadata.project scopes the session's code context while the request runs")
    void projectScope() throws Exception {
      final ClusterService service = f.build();
      final com.lantz.airouter.code.ProjectScope scope = new com.lantz.airouter.code.ProjectScope();
      service.setProjectScope(scope);
      final java.util.List<java.util.Optional<String>> seen = new java.util.ArrayList<>();
      when(f.fastAgent.chat("s", "hello"))
          .thenAnswer(
              inv -> {
                seen.add(scope.repoFor("s"));
                return "Hi!";
              });
      final com.fasterxml.jackson.databind.JsonNode body =
          new com.fasterxml.jackson.databind.ObjectMapper()
              .readTree("{\"metadata\":{\"project\":\"Ai-router\"}}");
      chat(service, request(Protocol.OPENAI, "hello").rawBody(body).build());
      chat(service, request(Protocol.OPENAI, "hello").build());
      assertEquals(List.of(java.util.Optional.of("Ai-router"), java.util.Optional.empty()), seen);
      assertEquals(java.util.Optional.empty(), scope.repoFor("s"));
    }

    @Test
    @DisplayName("a memory command is answered without a model and recorded (Ai-router#15)")
    void durableMemoryCommand() {
      final ClusterService service = f.build();
      final com.lantz.airouter.memory.DurableMemory durable =
          mock(com.lantz.airouter.memory.DurableMemory.class);
      when(durable.command("remember that I use Gradle"))
          .thenReturn(java.util.Optional.of("OK, I'll remember that: I use Gradle."));
      when(durable.command("hello")).thenReturn(java.util.Optional.empty());
      when(f.fastAgent.chat("s", "hello")).thenReturn("Hi!");
      service.setDurableMemory(durable);
      chat(service, request(Protocol.OPENAI, "remember that I use Gradle").build());
      assertEquals(List.of("OK, I'll remember that: I use Gradle."), texts());
      verify(f.fastAgent, never()).chat(anyString(), anyString());
      chat(service, request(Protocol.OPENAI, "hello").build());
      verify(f.fastAgent).chat("s", "hello");
    }

    @Test
    @DisplayName("metadata.rag_sources scopes the session's knowledge-base search while it runs")
    void ragScope() throws Exception {
      final ClusterService service = f.build();
      final com.lantz.airouter.rag.RagScope scope = new com.lantz.airouter.rag.RagScope();
      service.setRagScope(scope);
      final java.util.List<java.util.Set<String>> seen = new java.util.ArrayList<>();
      when(f.fastAgent.chat("s", "hello"))
          .thenAnswer(
              inv -> {
                seen.add(scope.sourcesFor("s"));
                return "Hi!";
              });
      final com.fasterxml.jackson.databind.JsonNode body =
          new com.fasterxml.jackson.databind.ObjectMapper()
              .readTree("{\"metadata\":{\"rag_sources\":[\"baeldung\"]}}");
      chat(service, request(Protocol.OPENAI, "hello").rawBody(body).build());
      chat(service, request(Protocol.OPENAI, "hello").build());
      assertEquals(List.of(java.util.Set.of("baeldung"), java.util.Set.of()), seen);
      assertEquals(java.util.Set.of(), scope.sourcesFor("s"));
    }

    @Test
    @DisplayName("an auxiliary request (Gemini scorer) runs on the session's :scorer twin")
    void auxiliary() {
      final ClusterService service = f.build();
      when(f.fastAgent.chat("s:scorer", "rate")).thenReturn("5");
      chat(service, request(Protocol.GEMINI, "rate").flag(ChatRequest.Flag.AUXILIARY).build());
      assertEquals(List.of("5"), texts());
      verify(f.mcpTools, never()).findMcpTool(anyString());
    }

    @Test
    @DisplayName("a request without a session gets a fresh one")
    void noSession() {
      final ClusterService service = f.build();
      when(f.fastAgent.chat(anyString(), eq("hello"))).thenReturn("Hi!");
      chat(service, ChatRequest.builder(Protocol.OLLAMA, "hello").build());
      assertEquals(List.of("Hi!"), texts());
    }

    @Test
    @DisplayName("progress is only forwarded on a streaming request")
    void noProgressBinding() {
      final ClusterService service = f.build();
      when(f.fastAgent.chat("s", "hello"))
          .thenAnswer(
              inv -> {
                assertFalse(ProgressContext.isSet());
                return "Hi!";
              });
      chat(service, request(Protocol.OPENAI, "hello").build());
      assertEquals(List.of("Hi!"), texts());
    }
  }

  @Nested
  @DisplayName("client history")
  class History {

    @Test
    @DisplayName("an authoritative history replaces the session's memory (user/assistant text)")
    void handedOff() {
      final SessionMemoryStore store = new SessionMemoryStore(30);
      final ClusterService service = f.store(store).build();
      when(f.fastAgent.chat("s", "and now?")).thenReturn("ok");
      chat(
          service,
          request(Protocol.OLLAMA, "and now?")
              .history(
                  List.of(
                      new ChatTurn("user", "first"),
                      new ChatTurn("tool", "tool output"),
                      new ChatTurn("assistant", "  "),
                      new ChatTurn("assistant", "reply")),
                  true)
              .build());
      final List<ChatMessage> memory = store.getMessages("s");
      assertEquals(2, memory.size());
    }

    @Test
    @DisplayName("a non-authoritative history leaves memory alone")
    void notHandedOff() {
      final SessionMemoryStore store = new SessionMemoryStore(30);
      final ClusterService service = f.store(store).build();
      f.memory.recordToMemory("q", "a", "s");
      when(f.fastAgent.chat("s", "hello")).thenReturn("ok");
      chat(
          service,
          request(Protocol.OPENAI, "hello")
              .history(List.of(new ChatTurn("user", "x")), false)
              .build());
      assertEquals(2, store.getMessages("s").size());
    }

    @Test
    @DisplayName("a reference to a generated image in the history becomes an image edit")
    void imageEdit() {
      final ClusterService service = f.build();
      when(f.fastAgent.chat(eq("s"), anyString())).thenReturn("ok");
      chat(
          service,
          request(Protocol.OPENAI, "make that image darker")
              .history(
                  List.of(
                      new ChatTurn("user", "draw a cat"),
                      new ChatTurn("assistant", "![Generated image](http://h/cat.png)")),
                  true)
              .build());
      verify(f.mcpTools).findMcpTool("[[EDIT_IMAGE_URL:http://h/cat.png]] make that image darker");
    }
  }

  @Nested
  @DisplayName("client tools (Claude Code)")
  class ClientTools {

    @Test
    @DisplayName("a tool match asks the client to run it, named as the client knows it")
    void toolUse() {
      final ClusterService service = f.build();
      when(f.mcpTools.findMcpTool("draw a red fox")).thenReturn("generate_image");
      when(f.mcpTools.mcpServerName()).thenReturn("private-cluster");
      chat(
          service,
          request(Protocol.ANTHROPIC, "draw a red fox").stream(true)
              .flag(ChatRequest.Flag.CLIENT_TOOLS)
              .build());
      assertEquals(
          List.of(
              new ChatEvent.ToolUse(
                  "mcp__private-cluster__generate_image",
                  new ObjectMapper().createObjectNode().put("prompt", "draw a red fox"))),
          events);
    }

    @Test
    @DisplayName("a slash command names the tool directly")
    void slashTool() {
      final ClusterService service = f.build();
      when(f.mcpTools.mcpServerName()).thenReturn("private-cluster");
      chat(
          service,
          request(Protocol.ANTHROPIC, "a red fox").stream(true)
              .slashTool("generate_image")
              .flag(ChatRequest.Flag.CLIENT_TOOLS)
              .build());
      assertEquals(
          "mcp__private-cluster__generate_image", ((ChatEvent.ToolUse) events.get(0)).name());
    }

    @Test
    @DisplayName("a tool whose required arguments are missing gets a message instead")
    void missingArguments() {
      final ClusterService service = f.build();
      when(f.mcpTools.findMcpTool("comment on the issue")).thenReturn("add_comment");
      when(f.mcpTools.toolDefinitions())
          .thenReturn(
              List.of(
                  ToolDefinition.of(
                      "add_comment",
                      "comment",
                      List.of(new ToolParameter("body", "text"), new ToolParameter("repo", "r")),
                      p -> true,
                      (a, k) -> null)));
      chat(
          service,
          request(Protocol.ANTHROPIC, "comment on the issue").stream(true)
              .flag(ChatRequest.Flag.CLIENT_TOOLS)
              .build());
      assertTrue(texts().get(0).contains("missing required information: repo"));
    }

    @Test
    @DisplayName("without a tool match a client-tools request is answered normally")
    void noMatch() {
      final ClusterService service = f.build();
      fastStreams("Hi");
      chat(
          service,
          request(Protocol.ANTHROPIC, "hello").model("claude-sonnet-4-6").stream(true)
              .flag(ChatRequest.Flag.CLIENT_TOOLS)
              .build());
      assertEquals(List.of("Hi"), texts());
    }
  }

  @Nested
  @DisplayName("client tool results")
  class ToolResults {

    private ChatRequest result(final String tool, final boolean stream) {
      return request(Protocol.ANTHROPIC, "").stream(stream)
          .toolResult(new ChatRequest.ToolResult(tool, "# Weather for Boston\nSunny", "Boston"))
          .build();
    }

    private void narratedTool() {
      final ToolDefinition weather =
          new ToolDefinition("get_weather_forecast", "w", List.of(), p -> false, (a, k) -> null) {
            @Override
            public boolean needsNarration() {
              return true;
            }
          };
      when(f.mcpTools.toolDefinitions()).thenReturn(List.of(weather));
    }

    @Test
    @DisplayName("a tool that needs no narration is passed through verbatim")
    void verbatim() {
      final ClusterService service = f.build();
      chat(service, result("generate_image", true));
      assertEquals(List.of("# Weather for Boston\nSunny"), texts());
    }

    @Test
    @DisplayName("an unnamed tool is passed through verbatim")
    void unnamed() {
      final ClusterService service = f.build();
      chat(service, result(null, false));
      assertEquals(List.of("# Weather for Boston\nSunny"), texts());
    }

    @Test
    @DisplayName("a narrated tool streams the fast model's narration of the question")
    void narratedStream() {
      final ClusterService service = f.build();
      narratedTool();
      fastStreams("It's", " sunny.");
      chat(service, result("get_weather_forecast", true));
      assertAll(
          () -> assertEquals(List.of("It's", " sunny."), texts()),
          () -> assertEquals(new ChatEvent.Done(2), events.get(events.size() - 1)));
      verify(f.fastStream).stream(
          any(),
          eq(List.of()),
          startsWith("Question: What is the weather in Boston?"),
          eq(List.of()),
          isNull(),
          any());
    }

    @Test
    @DisplayName("a narrated tool on a non-streaming request is narrated through dispatch")
    void narratedNonStream() {
      final ClusterService service = f.build();
      narratedTool();
      when(f.fastAgent.chat(eq("s"), startsWith("Question: What is the weather in Boston?")))
          .thenReturn("Sunny.");
      chat(service, result("get_weather_forecast", false));
      assertEquals(List.of("Sunny."), texts());
    }
  }

  @Nested
  @DisplayName("streaming")
  class Streaming {

    @Test
    @DisplayName("a specialist category streams through its route")
    void specialistStreams() {
      final ClusterService service = f.build();
      when(f.ragAgent.answerStream(eq("s"), eq("What is IDIC?"), any()))
          .thenReturn(TestTokenStream.of("A", "B"));
      chat(service, request(Protocol.OPENAI, "What is IDIC?").model("rag").stream(true).build());
      assertEquals(List.of("A", "B"), texts());
    }

    @Test
    @DisplayName("a Claude Code specialist streams through the coalescer")
    void anthropicSpecialist() {
      final ClusterService service = f.build();
      when(f.coderAgent.code("s", "write a loop")).thenReturn(TestTokenStream.of("for", " ;;"));
      chat(
          service, request(Protocol.ANTHROPIC, "write a loop").model("coder").stream(true).build());
      assertEquals(List.of("for", " ;;"), texts());
    }

    @Test
    @DisplayName("a structured-output request is not classified")
    void structuredOutput() {
      final ClusterService service = f.decides("Name this", "code").build();
      when(f.localConfig.getDefaultModelName()).thenReturn("qwen-fast");
      fastStreams("Title");
      chat(
          service,
          request(Protocol.ANTHROPIC, "Name this").model("auto").stream(true)
              .flag(ChatRequest.Flag.STRUCTURED_OUTPUT)
              .build());
      assertEquals(List.of("Title"), texts());
      verify(f.classifier, never()).announce(any());
    }

    @Test
    @DisplayName("the live fast stream: default model, client history, progress, token count")
    void liveStream() {
      final ClusterService service = f.build();
      fastStreams("Hel", "lo");
      final List<ChatTurn> history = List.of(new ChatTurn("user", "before"));
      chat(
          service,
          request(Protocol.OPENAI, "hello").history(history, false).images(List.of("img")).stream(
                  true)
              .build());
      assertEquals(
          List.of(
              new ChatEvent.Progress("working"),
              new ChatEvent.Text("Hel"),
              new ChatEvent.Text("lo"),
              new ChatEvent.Done(2)),
          events);
      verify(f.fastStream).stream(
          any(), eq(history), eq("hello"), eq(List.of("img")), isNull(), any());
      assertFalse(ProgressContext.isSet(), "progress sink cleared afterwards");
    }

    @Test
    @DisplayName("fast and a model on the fast node stream that model")
    void fastNodeModel() {
      final ClusterService service = f.build();
      when(f.localConfig.getDefaultModelName()).thenReturn("qwen-fast");
      fastStreams("x");
      chat(service, request(Protocol.OLLAMA, "hello").model("fast").stream(true).build());
      verify(f.fastStream).stream(any(), anyList(), eq("hello"), anyList(), eq("qwen-fast"), any());
    }

    @Test
    @DisplayName("a known model off the fast node is dispatched")
    void knownModel() {
      final ClusterService service = f.build();
      when(f.localConfig.getDefaultModelUrl()).thenReturn("http://fast:11434");
      when(f.backendRegistry.resolve("llama3:70b"))
          .thenReturn(List.of(ollamaBackend("big", "llama3:70b", "plan")));
      when(f.plannerAgent.plan("s", "hello")).thenReturn("From llama.");
      chat(service, request(Protocol.OLLAMA, "hello").model("llama3:70b").stream(true).build());
      assertFalse(texts().isEmpty());
      verify(f.fastStream, never()).stream(any(), anyList(), anyString(), anyList(), any(), any());
    }

    @Test
    @DisplayName("an Ollama client's unknown model gets the fallback category")
    void ollamaFallback() {
      final ClusterService service = f.ollamaFallback("code").build();
      when(f.coderAgent.code("s", "hello")).thenReturn(TestTokenStream.of("Coded."));
      chat(service, request(Protocol.OLLAMA, "hello").model("default").stream(true).build());
      assertEquals(List.of("Coded."), texts());
    }

    @Test
    @DisplayName("another protocol's unknown model streams from the fast model")
    void unknownModelOtherProtocol() {
      final ClusterService service = f.ollamaFallback("coder").build();
      fastStreams("Hi");
      chat(
          service,
          request(Protocol.ANTHROPIC, "hello").model("claude-sonnet-4-6").stream(true).build());
      assertEquals(List.of("Hi"), texts());
    }

    @Test
    @DisplayName("a tool match goes through the fast route, which runs the tool")
    void toolRoute() throws Exception {
      final ClusterService service = f.build();
      final ObjectNode args = new ObjectMapper().createObjectNode();
      final ArrayNode toolResult = new ObjectMapper().createArrayNode();
      when(f.mcpTools.findMcpTool("weather in Boston?")).thenReturn("get_weather_forecast");
      when(f.toolCalls.buildToolArguments(any(), any(), any(), any())).thenReturn(args);
      when(f.mcpTools.dispatchToolCall(any(), eq(args), any())).thenReturn(toolResult);
      when(f.toolCalls.extractTextFromToolResult(toolResult)).thenReturn("Sunny");
      when(f.fastAgent.chat(eq("s"), anyString())).thenReturn("It's sunny.");
      chat(service, request(Protocol.OPENAI, "weather in Boston?").stream(true).build());
      assertEquals(List.of("It's sunny."), texts());
      verify(f.fastStream, never()).stream(any(), anyList(), anyString(), anyList(), any(), any());
    }

    @Test
    @DisplayName("a context tool match (with the previous user turn) goes through the fast route")
    void contextToolRoute() {
      final ClusterService service = f.store(new SessionMemoryStore(30)).build();
      f.memory.recordToMemory("weather in Miami?", "Hot.", "s");
      when(f.mcpTools.findMcpTool("weather in Miami?\nand Dallas?")).thenReturn("w");
      when(f.fastAgent.chat("s", "and Dallas?")).thenReturn("Warm.");
      chat(service, request(Protocol.OPENAI, "and Dallas?").stream(true).build());
      assertFalse(texts().isEmpty());
      verify(f.fastStream, never()).stream(any(), anyList(), anyString(), anyList(), any(), any());
    }

    @Test
    @DisplayName("a reply to a pending confirmation goes through the fast route")
    void confirmationRoute() {
      final com.lantz.airouter.memory.PendingToolCallStore pending =
          mock(com.lantz.airouter.memory.PendingToolCallStore.class);
      when(pending.hasPending("s")).thenReturn(true);
      final ClusterService service = f.pending(pending).build();
      when(f.fastAgent.chat("s", "yes")).thenReturn("Cancelled.");
      chat(service, request(Protocol.OPENAI, "yes").stream(true).build());
      assertEquals(List.of("Cancelled."), texts());
    }
  }

  @Test
  @DisplayName("models and the default model come from the cluster config")
  void models() {
    final ClusterService service = f.build();
    when(f.localConfig.getModelsList()).thenReturn(new String[][] {{"auto", "Default"}, {"bare"}});
    when(f.localConfig.getDefaultModelName()).thenReturn("qwen-fast");
    assertAll(
        () ->
            assertEquals(
                List.of(new ModelInfo("auto", "Default"), new ModelInfo("bare", "bare")),
                service.models()),
        () -> assertEquals("qwen-fast", service.defaultModel()));
  }
}
