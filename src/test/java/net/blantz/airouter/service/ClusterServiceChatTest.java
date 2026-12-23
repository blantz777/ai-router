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

import static net.blantz.airouter.service.RoutingFixture.ollamaBackend;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import net.blantz.airouter.TestTokenStream;
import net.blantz.airouter.classifier.PromptClassifier;
import net.blantz.airouter.code.ProjectScope;
import net.blantz.airouter.config.LocalConfig;
import net.blantz.airouter.feedback.RequestTrace;
import net.blantz.airouter.memory.DurableMemory;
import net.blantz.airouter.memory.SessionMemoryStore;
import net.blantz.airouter.rag.RagScope;
import net.blantz.airouter.utils.ProgressContext;
import net.blantz.protocol.backend.ChatEvent;
import net.blantz.protocol.backend.ChatRequest;
import net.blantz.protocol.backend.ChatTurn;
import net.blantz.protocol.backend.ModelInfo;
import net.blantz.protocol.backend.Protocol;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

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

  private static JsonNode body(final String json) throws Exception {
    return new ObjectMapper().readTree(json);
  }

  /** A request id no other test has used: traces are kept by id for the whole test run. */
  private static String newRequestId() {
    return "rid-" + UUID.randomUUID();
  }

  /** A request body carrying {@code metadata.request_id}, as Spock sends it. */
  private static JsonNode withRequestId(final String id) throws Exception {
    return body("{\"metadata\":{\"request_id\":\"" + id + "\"}}");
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
                    net.blantz.airouter.config.RequestTokens.class.getDeclaredMethod(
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
      final net.blantz.airouter.code.ProjectScope scope =
          new net.blantz.airouter.code.ProjectScope();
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
    @DisplayName("a memory command is answered without a model, recorded and traced (Ai-router#15)")
    void durableMemoryCommand() throws Exception {
      final SessionMemoryStore store = new SessionMemoryStore(30);
      final ClusterService service = f.store(store).build();
      final DurableMemory durable = mock(DurableMemory.class);
      when(durable.command("remember that I use Gradle"))
          .thenReturn(Optional.of("OK, I'll remember that: I use Gradle."));
      when(durable.command("hello")).thenReturn(Optional.empty());
      when(f.fastAgent.chat("s", "hello")).thenReturn("Hi!");
      service.setDurableMemory(durable);
      final String id = newRequestId();
      chat(
          service,
          request(Protocol.OPENAI, "remember that I use Gradle")
              .rawBody(withRequestId(id))
              .build());
      assertEquals(
          List.of(
              new ChatEvent.Text("OK, I'll remember that: I use Gradle."), new ChatEvent.Done(0)),
          events);
      verify(f.fastAgent, never()).chat(anyString(), anyString());
      // The exchange joins the conversation, so a later turn can refer back to it.
      final List<ChatMessage> recorded = store.getMessages("s");
      assertEquals(2, recorded.size());
      assertEquals("remember that I use Gradle", ((UserMessage) recorded.get(0)).singleText());
      assertEquals("OK, I'll remember that: I use Gradle.", ((AiMessage) recorded.get(1)).text());
      assertEquals("memory", RequestTrace.find(id).orElseThrow().route());
      chat(service, request(Protocol.OPENAI, "hello").build());
      verify(f.fastAgent).chat("s", "hello");
    }

    @Test
    @DisplayName("a side request is never read as a memory command")
    void aSideRequestIsNeverAMemoryCommand() {
      final ClusterService service = f.build();
      final DurableMemory durable = mock(DurableMemory.class);
      when(durable.command("remember x")).thenReturn(Optional.of("Noted."));
      service.setDurableMemory(durable);
      when(f.fastAgent.chat("s:scorer", "remember x")).thenReturn("scored");
      chat(
          service, request(Protocol.GEMINI, "remember x").flag(ChatRequest.Flag.AUXILIARY).build());
      assertEquals(List.of("scored"), texts());
      verify(durable, never()).command(anyString());
    }

    @Test
    @DisplayName("a request asking for JSON is answered by structured output, traced as structured")
    void structuredOutputAnswers() throws Exception {
      final ClusterService service = f.build();
      final StructuredOutputService structured = mock(StructuredOutputService.class);
      service.setStructuredOutput(structured);
      final String id = newRequestId();
      final ChatRequest json = request(Protocol.OPENAI, "q").rawBody(withRequestId(id)).build();
      when(structured.handles(json)).thenReturn(true);
      chat(service, json);
      verify(structured).answer(eq(json), any());
      verify(f.fastAgent, never()).chat(anyString(), anyString());
      assertEquals("structured", RequestTrace.find(id).orElseThrow().route());

      // A request it doesn't take is routed as usual.
      when(f.fastAgent.chat("s", "plain")).thenReturn("answer");
      chat(service, request(Protocol.OPENAI, "plain").build());
      assertEquals(List.of("answer"), texts());
    }

    @Test
    @DisplayName("a trace is kept under a textual metadata.request_id; a number isn't an id")
    void aTraceIsKeptUnderATextualRequestId() throws Exception {
      final ClusterService service = f.build();
      when(f.fastAgent.chat("s", "hello")).thenReturn("Hi!");
      final String id = newRequestId();
      chat(service, request(Protocol.OPENAI, "hello").rawBody(withRequestId(id)).build());
      assertTrue(RequestTrace.find(id).isPresent());
      final long number = Math.abs(UUID.randomUUID().getMostSignificantBits() % 1_000_000_000L);
      chat(
          service,
          request(Protocol.OPENAI, "hello")
              .rawBody(body("{\"metadata\":{\"request_id\":" + number + "}}"))
              .build());
      assertFalse(RequestTrace.find(Long.toString(number)).isPresent());
    }

    @Test
    @DisplayName("a request that names no project or sources leaves the session's scopes alone")
    void anUnscopedRequestLeavesTheScopesAlone() throws Exception {
      final ClusterService service = f.build();
      final ProjectScope projects = new ProjectScope();
      final RagScope sources = new RagScope();
      service.setProjectScope(projects);
      service.setRagScope(sources);
      // Another request of the same session is still running with its own scope.
      projects.set("s", "spock");
      sources.set("s", body("[\"baeldung\"]"));
      final List<Optional<String>> projectSeen = new ArrayList<>();
      when(f.fastAgent.chat("s", "hello"))
          .thenAnswer(
              inv -> {
                projectSeen.add(projects.repoFor("s"));
                return "Hi!";
              });

      chat(service, request(Protocol.OPENAI, "hello").build());
      // A project that isn't a name, and sources that name nothing, scope nothing either.
      chat(
          service,
          request(Protocol.OPENAI, "hello")
              .rawBody(body("{\"metadata\":{\"project\":7,\"rag_sources\":[]}}"))
              .build());

      assertEquals(List.of(Optional.of("spock"), Optional.of("spock")), projectSeen);
      assertEquals(Optional.of("spock"), projects.repoFor("s"), "the other request's project");
      assertEquals(Set.of("baeldung"), sources.sourcesFor("s"), "the other request's sources");
    }

    @Test
    @DisplayName("metadata.rag_sources scopes the session's knowledge-base search while it runs")
    void ragScope() throws Exception {
      final ClusterService service = f.build();
      final net.blantz.airouter.rag.RagScope scope = new net.blantz.airouter.rag.RagScope();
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
      final ArgumentCaptor<String> session = ArgumentCaptor.forClass(String.class);
      verify(f.fastAgent).chat(session.capture(), eq("hello"));
      // A generated id of its own, not the text of a missing one.
      assertEquals(session.getValue(), UUID.fromString(session.getValue()).toString());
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

    @Test
    @DisplayName("a non-streamed request leaves its caller's progress sink in place")
    void theCallersProgressSinkIsKept() {
      final ClusterService service = f.build();
      when(f.fastAgent.chat("s", "hello")).thenReturn("Hi!");
      ProgressContext.set(message -> {});
      try {
        chat(service, request(Protocol.OPENAI, "hello").build());
        assertTrue(ProgressContext.isSet());
      } finally {
        ProgressContext.clear();
      }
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
    @DisplayName("a request without a session keeps its history under the session it is given")
    void aSessionlessRequestKeepsItsHistoryUnderItsFreshSession() {
      final SessionMemoryStore store = new SessionMemoryStore(30);
      final ClusterService service = f.store(store).build();
      when(f.fastAgent.chat(anyString(), eq("and now?"))).thenReturn("ok");
      chat(
          service,
          ChatRequest.builder(Protocol.OLLAMA, "and now?")
              .history(
                  List.of(new ChatTurn("user", "first"), new ChatTurn("assistant", "reply")), true)
              .build());
      final ArgumentCaptor<String> session = ArgumentCaptor.forClass(String.class);
      verify(f.fastAgent).chat(session.capture(), eq("and now?"));
      assertEquals(2, store.getMessages(session.getValue()).size());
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
    @DisplayName("an auto request the classifier sends to a specialist streams from it")
    void anAutoRequestClassifiedAsASpecialistStreamsFromIt() {
      final ClusterService service = f.decides("write a loop", "code").build();
      when(f.coderAgent.code("s", "write a loop")).thenReturn(TestTokenStream.of("for", " ;;"));
      chat(service, request(Protocol.OPENAI, "write a loop").model("auto").stream(true).build());
      assertEquals(List.of("for", " ;;"), texts());
      verify(f.classifier).announce(any());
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
    @DisplayName("a structured-output request naming a specialist streams from it, unclassified")
    void structuredOutputForASpecialist() {
      final ClusterService service = f.build();
      when(f.coderAgent.code("s", "q")).thenReturn(TestTokenStream.of("{", "}"));
      chat(
          service,
          request(Protocol.OPENAI, "q").model("coder").stream(true)
              .flag(ChatRequest.Flag.STRUCTURED_OUTPUT)
              .build());
      assertEquals(List.of("{", "}"), texts());
      verify(f.classifier, never()).announce(any());
    }

    @Test
    @DisplayName("only Claude Code's specialist streams are held for a duplicate request")
    void onlyClaudeCodeSpecialistsAreCoalesced() {
      final ClusterService service = f.build();
      f.coalescer.useClock(System::currentTimeMillis, 50);
      // What a duplicate for this session and category gets while the first answer is written: it
      // waits for that answer (here on the writing thread itself, so the wait can only run out),
      // or, when nothing holds the pair, runs on its own.
      final List<String> duplicate = new ArrayList<>();
      when(f.coderAgent.code("s", "write a loop"))
          .thenAnswer(
              inv -> {
                try {
                  duplicate.add(f.coalescer.answer("s:code", () -> "runs on its own"));
                } catch (IllegalStateException e) {
                  duplicate.add("waits for the first");
                }
                return TestTokenStream.of("for");
              });
      chat(service, request(Protocol.OPENAI, "write a loop").model("coder").stream(true).build());
      chat(
          service, request(Protocol.ANTHROPIC, "write a loop").model("coder").stream(true).build());
      assertEquals(List.of("runs on its own", "waits for the first"), duplicate);
      assertEquals(List.of("for", "for"), texts());
    }

    @Test
    @DisplayName("the live fast stream is traced with its route and the fast model")
    void theLiveStreamIsTraced() throws Exception {
      final ClusterService service = f.build();
      when(f.localConfig.getDefaultModelName()).thenReturn("qwen-fast");
      fastStreams("live");
      final String id = newRequestId();
      chat(
          service,
          request(Protocol.OPENAI, "hello").stream(true).rawBody(withRequestId(id)).build());
      final RequestTrace.Trace trace = RequestTrace.find(id).orElseThrow();
      assertEquals("fast-stream", trace.route());
      assertEquals(List.of("qwen-fast"), trace.models());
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
    @DisplayName("fast streams the fast model, also for an Ollama client with a fallback category")
    void fastNodeModel() {
      final ClusterService service = f.ollamaFallback("code").build();
      when(f.localConfig.getDefaultModelName()).thenReturn("qwen-fast");
      fastStreams("x");
      chat(service, request(Protocol.OLLAMA, "hello").model("fast").stream(true).build());
      assertEquals(List.of("x"), texts());
      verify(f.fastStream).stream(any(), anyList(), eq("hello"), anyList(), eq("qwen-fast"), any());
      verify(f.coderAgent, never()).code(anyString(), anyString());
    }

    @Test
    @DisplayName("a registry model off the fast node streams through its backend's route")
    void knownModel() {
      final ClusterService service = f.build();
      when(f.localConfig.getDefaultModelUrl()).thenReturn("http://fast:11434");
      when(f.backendRegistry.resolve("llama3:70b"))
          .thenReturn(List.of(ollamaBackend("big", "llama3:70b", "plan")));
      when(f.plannerAgent.planStream("s", "hello"))
          .thenReturn(TestTokenStream.of("From ", "llama."));
      chat(service, request(Protocol.OLLAMA, "hello").model("llama3:70b").stream(true).build());
      assertEquals(List.of("From ", "llama."), texts());
      verify(f.plannerAgent, never()).plan(anyString(), anyString());
      verify(f.fastStream, never()).stream(any(), anyList(), anyString(), anyList(), any(), any());
    }

    @Test
    @DisplayName("an Ollama client's unknown model gets the fallback category; other clients don't")
    void ollamaFallback() {
      final ClusterService service = f.ollamaFallback("code").build();
      when(f.coderAgent.code("s", "hello")).thenReturn(TestTokenStream.of("Coded."));
      fastStreams("live");
      chat(service, request(Protocol.OLLAMA, "hello").model("default").stream(true).build());
      assertEquals(List.of("Coded."), texts());
      chat(service, request(Protocol.OPENAI, "hello").model("default").stream(true).build());
      assertEquals(List.of("Coded.", "live"), texts());
      verify(f.coderAgent).code("s", "hello");
    }

    @Test
    @DisplayName("with no fallback category set, an Ollama client's unknown model streams live")
    void noOllamaFallbackSet() {
      final ClusterService service = f.ollamaFallback(null).build();
      fastStreams("live");
      chat(service, request(Protocol.OLLAMA, "hello").model("mystery").stream(true).build());
      assertEquals(List.of("live"), texts());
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
      final net.blantz.airouter.memory.PendingToolCallStore pending =
          mock(net.blantz.airouter.memory.PendingToolCallStore.class);
      when(pending.hasPending("s")).thenReturn(true);
      final ClusterService service = f.pending(pending).build();
      when(f.fastAgent.chat("s", "yes")).thenReturn("Cancelled.");
      chat(service, request(Protocol.OPENAI, "yes").stream(true).build());
      assertEquals(List.of("Cancelled."), texts());
    }
  }

  /**
   * The routing facade can't be brought to name a model that is known, off the fast node, no
   * specialist and yet an alias, so this one case runs over a stand-in for it.
   */
  @Test
  @DisplayName("a known alias with no stream of its own is dispatched and answers in one piece")
  void aKnownAliasWithoutAStreamAnswersWhole() {
    final ChatRouting routing = mock(ChatRouting.class);
    final ClusterService service =
        new ClusterService(
            routing,
            List.of(),
            mock(LocalConfig.class),
            f.fastStream,
            new ToolCallSupport(),
            new SpecialistCoalescer(),
            mock(NativeToolService.class),
            "");
    when(routing.fastStreamModel("groq")).thenReturn(Optional.empty());
    when(routing.isKnownModel("groq")).thenReturn(true);
    when(routing.decide("q", "groq", "s"))
        .thenReturn(
            new RouteDecision(
                "q",
                "s",
                null,
                Role.GROQ,
                "q",
                "q",
                new PromptClassifier.Decision("fast", "test", false),
                null,
                null,
                false,
                null,
                null,
                false));
    when(routing.dispatch("q", "groq", "s")).thenReturn("whole");
    chat(service, request(Protocol.OPENAI, "q").model("groq").stream(true).build());
    assertEquals(List.of("whole"), texts());
    verify(routing, never()).streamRegistry(any(), anyString(), anyList(), anyList(), any());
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
