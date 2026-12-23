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
import static net.blantz.airouter.service.RoutingFixture.strongResult;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import net.blantz.airouter.TestTokenStream;
import net.blantz.airouter.classifier.FollowUp;
import net.blantz.airouter.memory.PendingToolCallStore;
import net.blantz.airouter.memory.SessionMemoryStore;
import net.blantz.airouter.registry.BackendEntry;
import net.blantz.airouter.registry.BackendType;
import net.blantz.protocol.backend.ChatRequest;
import net.blantz.protocol.backend.ChatTurn;
import net.blantz.protocol.backend.Protocol;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * The {@link ClusterService} facade end to end over {@link RoutingFixture}: each routing entry
 * point reaches the right route ({@link ClusterServiceChatTest} covers {@code chat}). The routing
 * classes' own behaviour is tested in their own test classes.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ClusterService")
class ClusterServiceTest {

  private final RoutingFixture f = new RoutingFixture();
  private final List<String> pieces = new ArrayList<>();

  @Test
  @DisplayName("a request offering client tools goes to native tool calling, nothing else runs")
  void nativeToolCalling() {
    f.nativeTools = org.mockito.Mockito.mock(NativeToolService.class);
    final String requestId = "rid-" + java.util.UUID.randomUUID();
    final ObjectNode rawBody = new ObjectMapper().createObjectNode();
    rawBody.putObject("metadata").put("request_id", requestId);
    final net.blantz.protocol.backend.ChatRequest request =
        net.blantz.protocol.backend.ChatRequest.builder(
                net.blantz.protocol.backend.Protocol.ANTHROPIC, "fix the bug")
            .stream(true)
            .rawBody(rawBody)
            .build();
    when(f.nativeTools.handles(request)).thenReturn(true);
    final java.util.List<net.blantz.protocol.backend.ChatEvent> got = new java.util.ArrayList<>();
    final net.blantz.protocol.backend.ChatSink sink = got::add;
    f.build().chat(request, sink);
    // The sink is wrapped for the chat metrics (Ai-router#1); what it is given reaches the client.
    final org.mockito.ArgumentCaptor<net.blantz.protocol.backend.ChatSink> passed =
        org.mockito.ArgumentCaptor.forClass(net.blantz.protocol.backend.ChatSink.class);
    org.mockito.Mockito.verify(f.nativeTools)
        .answer(org.mockito.ArgumentMatchers.eq(request), passed.capture());
    passed.getValue().text("hi");
    org.junit.jupiter.api.Assertions.assertEquals(
        java.util.List.of(new net.blantz.protocol.backend.ChatEvent.Text("hi")), got);
    org.mockito.Mockito.verifyNoInteractions(f.fastAgent, f.coderAgent, f.plannerAgent);
    org.junit.jupiter.api.Assertions.assertEquals(
        "native-tools",
        net.blantz.airouter.feedback.RequestTrace.find(requestId).orElseThrow().route());
  }

  @Nested
  @DisplayName("dispatch")
  class Dispatch {

    @Test
    @DisplayName("routes planner alias to PlannerAgent")
    void routesToPlanner() {
      ClusterService service = f.build();
      when(f.plannerAgent.plan("sess1", "make a plan")).thenReturn("plan result");
      assertEquals("plan result", service.routing().dispatch("make a plan", "planner", "sess1"));
    }

    @Test
    @DisplayName("routes coder alias to CoderAgent")
    void routesToCoder() {
      ClusterService service = f.build();
      when(f.coderAgent.code("sess2", "write code")).thenReturn(TestTokenStream.of("code result"));
      assertEquals("code result", service.routing().dispatch("write code", "coder", "sess2"));
    }

    @Test
    @DisplayName("routes rag alias to RagAgent, looking for a tool once")
    void routesToRag() {
      ClusterService service = f.build();
      when(f.ragAgent.answer(eq("sess3"), eq("what does the doc say"), any()))
          .thenReturn(
              dev.langchain4j.service.Result.<String>builder().content("rag result").build());
      assertEquals(
          "rag result", service.routing().dispatch("what does the doc say", "rag", "sess3"));
      verify(f.mcpTools, times(1)).findMcpTool("what does the doc say");
    }

    @Test
    @DisplayName("findMcpTool (Claude Code's tool_use path) matches only the typed words")
    void findMcpToolIgnoresCode() {
      ClusterService service = f.build();
      when(f.mcpTools.findMcpTool("hi")).thenReturn(null);
      assertAll(
          () -> assertNull(service.routing().findMcpTool("```java A.java\n// create app\n```")),
          () -> assertNull(service.routing().findMcpTool("hi\n```java A.java\n// create app\n```")),
          () -> verify(f.mcpTools).findMcpTool("hi"),
          () -> verify(f.mcpTools, never()).findMcpTool(contains("create")));
    }

    @Test
    @DisplayName("routes 'fast' alias to FastAgent")
    void routesFastToFastAgent() {
      ClusterService service = f.build();
      when(f.fastAgent.chat("sess4", "hello")).thenReturn("fast result");
      assertEquals("fast result", service.routing().dispatch("hello", "fast", "sess4"));
    }

    @Test
    @DisplayName("routes unknown model to FastAgent (registry miss)")
    void routesUnknownToFastAgent() {
      ClusterService service = f.build();
      when(f.localConfig.getDefaultModelName()).thenReturn("qwen2.5:7b");
      when(f.fastAgent.chat("sess5", "hello")).thenReturn("fast fallback");
      assertEquals(
          "fast fallback", service.routing().dispatch("hello", "unknown-model-xyz", "sess5"));
    }

    @Test
    @DisplayName("routes null model hint to FastAgent")
    void routesNullModelHint() {
      ClusterService service = f.build();
      when(f.localConfig.getDefaultModelName()).thenReturn("qwen2.5:7b");
      when(f.fastAgent.chat("sess6", "hello")).thenReturn("fast default");
      assertEquals("fast default", service.routing().dispatch("hello", null, "sess6"));
    }

    @Test
    @DisplayName("generates random session id when sessionId is null")
    void generatesSessionIdWhenNull() {
      ClusterService service = f.build();
      when(f.localConfig.getDefaultModelName()).thenReturn("qwen2.5:7b");
      when(f.fastAgent.chat(anyString(), eq("hello"))).thenReturn("ok");
      service.routing().dispatch("hello", null, null);
      verify(f.fastAgent).chat(argThat(id -> id != null && !id.isEmpty()), eq("hello"));
    }

    @Test
    @DisplayName("routes review alias to parallelCriticReview")
    void routesToReview() {
      ClusterService service = f.build();
      when(f.critic1Agent.review(anyString(), anyString()))
          .thenReturn(TestTokenStream.of("c1 review"));
      when(f.critic2Agent.review(anyString(), anyString()))
          .thenReturn(TestTokenStream.of("c2 review"));
      String result = service.routing().dispatch("review this code", "review", "sess7");
      assertAll(
          () -> assertTrue(result.contains("Critic 1")),
          () -> assertTrue(result.contains("Critic 2")));
    }

    @Test
    @DisplayName("Claude model name routes to FastAgent (no alias entry)")
    void claudeModelRoutesToFastAgent() {
      ClusterService service = f.build();
      when(f.localConfig.getDefaultModelName()).thenReturn("qwen2.5:7b");
      when(f.fastAgent.chat("sess8", "hello")).thenReturn("fast response");
      assertAll(
          () ->
              assertEquals(
                  "fast response",
                  service.routing().dispatch("hello", "claude-sonnet-4-6", "sess8")),
          () -> verifyNoInteractions(f.plannerAgent, f.coderAgent));
    }

    @Test
    @DisplayName("a registry model is dispatched to its backend")
    void registryModel() {
      ClusterService service = f.build();
      BackendEntry backend = ollamaBackend("coder-node", "qwen2.5-coder:7b", "code");
      when(f.backendRegistry.resolve("qwen2.5-coder:7b")).thenReturn(List.of(backend));
      when(f.coderAgent.code("b1", "build it")).thenReturn(TestTokenStream.of("agent code out"));
      assertEquals(
          "agent code out", service.routing().dispatch("build it", "qwen2.5-coder:7b", "b1"));
    }

    @Test
    @DisplayName("a brainiac alias goes through the provider switch")
    void brainiacAlias() {
      ClusterService service = f.groq().build();
      when(f.groqMock.isEnabled()).thenReturn(true);
      when(f.groqMock.generate("deep question", "g2")).thenReturn("Groq answer.");
      assertEquals("Groq answer.", service.routing().dispatch("deep question", "brainiac", "g2"));
      verifyNoInteractions(f.strongAgent, f.critic1Agent);
    }
  }

  @Nested
  @DisplayName("dispatch: tools first")
  class DispatchTools {

    private ObjectNode toolReturns(String text) throws Exception {
      ObjectNode args = new ObjectMapper().createObjectNode();
      ArrayNode toolResult = new ObjectMapper().createArrayNode();
      when(f.toolCalls.buildToolArguments(any(), any(), any(), any())).thenReturn(args);
      when(f.mcpTools.dispatchToolCall(any(), eq(args), any())).thenReturn(toolResult);
      when(f.toolCalls.extractTextFromToolResult(toolResult)).thenReturn(text);
      return args;
    }

    @Test
    @DisplayName("an auto request naming a tool is answered by it, without classifying")
    void toolBeforeClassifier() throws Exception {
      ClusterService service = f.build();
      when(f.mcpTools.findMcpTool("what is the weather")).thenReturn("get_weather_forecast");
      toolReturns("Sunny, 25C");
      when(f.fastAgent.chat(eq("sess-tool"), contains("Sunny, 25C"))).thenReturn("It is sunny.");

      assertEquals(
          "It is sunny.", service.routing().dispatch("what is the weather", "auto", "sess-tool"));
      verify(f.classifier, never()).announce(any());
    }

    @Test
    @DisplayName("scorer session skips MCP tool detection")
    void scorerSessionSkipsTool() {
      ClusterService service = f.decides("rate this 1-10", "fast").build();
      when(f.fastAgent.chat("sess-1:scorer", "rate this 1-10")).thenReturn("scored");
      assertAll(
          () ->
              assertEquals(
                  "scored", service.routing().dispatch("rate this 1-10", "auto", "sess-1:scorer")),
          () -> verify(f.mcpTools, never()).findMcpTool(anyString()));
    }

    @Test
    @DisplayName("tool dispatch failure falls through to normal routing")
    void toolFailureFallsThrough() throws Exception {
      ClusterService service = f.decides("weather please", "fast").build();
      when(f.mcpTools.findMcpTool(anyString())).thenReturn("get_weather_forecast");
      when(f.toolCalls.buildToolArguments(any(), any(), any(), any()))
          .thenReturn(new ObjectMapper().createObjectNode());
      when(f.mcpTools.dispatchToolCall(any(), any(), any()))
          .thenThrow(new RuntimeException("tool boom"));
      when(f.fastAgent.chat("sess-fail", "weather please")).thenReturn("recovered");

      assertEquals("recovered", service.routing().dispatch("weather please", "auto", "sess-fail"));
      // The failed tool is not retried by the category route later in the same request.
      verify(f.mcpTools, times(1)).dispatchToolCall(any(), any(), any());
    }

    @Test
    @DisplayName("a failed tool runs once on every route: alias, default, registry agent failover")
    void failedToolRunsOncePerRoute() throws Exception {
      ClusterService service = f.decides("weather please", "fast").build();
      when(f.mcpTools.findMcpTool(anyString())).thenReturn("get_weather_forecast");
      when(f.toolCalls.buildToolArguments(any(), any(), any(), any()))
          .thenReturn(new ObjectMapper().createObjectNode());
      when(f.mcpTools.dispatchToolCall(any(), any(), any()))
          .thenThrow(new RuntimeException("tool boom"));
      when(f.localConfig.getDefaultModelName()).thenReturn("qwen3.5:4b");
      when(f.fastAgent.chat(anyString(), eq("weather please"))).thenReturn("recovered");
      when(f.plannerAgent.plan("p", "weather please")).thenReturn("planned");
      BackendEntry a = ollamaBackend("a", "qwen-plan", "plan");
      BackendEntry b = ollamaBackend("b", "qwen-plan", "plan");
      when(f.backendRegistry.resolve("qwen-plan")).thenReturn(List.of(a, b));
      when(f.plannerAgent.plan("r", "weather please"))
          .thenThrow(new RuntimeException("refused", new java.net.ConnectException()))
          .thenReturn("second node");

      assertAll(
          () ->
              assertEquals("recovered", service.routing().dispatch("weather please", "fast", "f1")),
          () -> assertEquals("recovered", service.routing().dispatch("weather please", null, "f2")),
          () ->
              assertEquals("planned", service.routing().dispatch("weather please", "planner", "p")),
          () ->
              assertEquals(
                  "second node", service.routing().dispatch("weather please", "qwen-plan", "r")),
          () -> verify(f.mcpTools, times(4)).dispatchToolCall(any(), any(), any()));
    }

    @Test
    @DisplayName(
        "every route runs the same tool step: context match, narration, recorded to memory")
    void sameToolStepOnEveryRoute() throws Exception {
      SessionMemoryStore store = new SessionMemoryStore(30);
      ClusterService service = f.store(store).autoUpgrade().build();
      when(f.mcpTools.findMcpTool("and in Tampa?")).thenReturn(null);
      when(f.mcpTools.findMcpTool("weather in Boston?\nand in Tampa?"))
          .thenReturn("get_weather_forecast");
      toolReturns("Tampa: sunny");
      when(f.fastAgent.chat(anyString(), contains("Tampa: sunny"))).thenReturn("Sunny in Tampa.");
      when(f.localConfig.getDefaultModelName()).thenReturn("qwen3.5:4b");
      when(f.backendRegistry.resolve("claude-sonnet-5-5")).thenReturn(List.of());

      // fast alias, auto, no hint, a specialist alias and an unknown model (registry miss)
      String[] hints = {"fast", "auto", null, "brainiac", "claude-sonnet-5-5"};
      for (int i = 0; i < hints.length; i++) {
        String sid = "ctx-" + i;
        f.memory.recordToMemory("weather in Boston?", "Boston: rain", sid);
        assertEquals("Sunny in Tampa.", service.routing().dispatch("and in Tampa?", hints[i], sid));
        assertEquals(4, store.getMessages(sid).size(), "recorded for hint " + hints[i]);
      }
      verify(f.classifier, never()).announce(any());
      verifyNoInteractions(f.strongAgent, f.groqMock);
    }

    @Test
    @DisplayName("a registry model proxied to its backend never runs keyword tools")
    void proxiedRegistryModelSkipsTools() {
      PendingToolCallStore pending = new PendingToolCallStore(10);
      ClusterService service = f.pending(pending).build();
      pending.put("px", "add_comment", new ObjectMapper().createObjectNode());
      when(f.mcpTools.findMcpTool("yes, draw a cat")).thenReturn("generate_image");
      BackendEntry cloud = RoutingFixture.cloudBackend("openai", BackendType.OPENAI);
      when(f.backendRegistry.resolve("gpt-5")).thenReturn(List.of(cloud));
      when(f.proxyService.forward("yes, draw a cat", cloud, "gpt-5", "px"))
          .thenReturn("model says");

      assertEquals("model says", service.routing().dispatch("yes, draw a cat", "gpt-5", "px"));
      assertAll(
          () -> verify(f.mcpTools, never()).dispatchToolCall(any(), any(), any()),
          () -> assertTrue(pending.hasPending("px")));
    }

    @Test
    @DisplayName("when every proxied backend fails, the fallback route runs the tool step")
    void proxyFallbackRunsToolStep() throws Exception {
      ClusterService service = f.build();
      when(f.mcpTools.findMcpTool("draw a cat")).thenReturn("generate_image");
      toolReturns("Image generated successfully\nURL: http://host/cat.png");
      BackendEntry cloud = RoutingFixture.cloudBackend("openai", BackendType.OPENAI);
      when(f.backendRegistry.resolve("gpt-5")).thenReturn(List.of(cloud));
      when(f.proxyService.forward(any(), any(), any(), any())).thenThrow(new RuntimeException("x"));

      assertTrue(service.routing().dispatch("draw a cat", "gpt-5", "pf").contains("cat.png"));
    }

    @Test
    @DisplayName("an affirmative reply runs the held tool before any routing")
    void affirmativeReplyExecutesHeldTool() throws Exception {
      PendingToolCallStore store = new PendingToolCallStore(10);
      ClusterService service = f.pending(store).build();
      ObjectNode args = new ObjectMapper().createObjectNode().put("body", "nice PR!");
      store.put("sc2", "add_comment_to_pending_review", args);
      ArrayNode toolResult = new ObjectMapper().createArrayNode();
      when(f.mcpTools.dispatchToolCall("add_comment_to_pending_review", args, "sc2"))
          .thenReturn(toolResult);
      when(f.toolCalls.extractTextFromToolResult(toolResult)).thenReturn("Comment posted.");
      when(f.fastAgent.chat(eq("sc2"), contains("Comment posted."))).thenReturn("Done!");

      assertEquals("Done!", service.routing().dispatch("yes", "auto", "sc2"));
      verify(f.classifier, never()).announce(any());
    }

    @Test
    @DisplayName("non-affirmative reply cancels the held tool and falls through to normal routing")
    void nonAffirmativeReplyCancels() {
      PendingToolCallStore store = new PendingToolCallStore(10);
      ClusterService service = f.pending(store).decides("actually never mind", "fast").build();
      store.put("sc3", "add_comment_to_pending_review", new ObjectMapper().createObjectNode());
      when(f.fastAgent.chat("sc3", "actually never mind")).thenReturn("OK.");

      assertAll(
          () ->
              assertEquals("OK.", service.routing().dispatch("actually never mind", "auto", "sc3")),
          () -> verify(f.mcpTools, never()).dispatchToolCall(any(), any(), any()),
          () -> assertTrue(store.consume("sc3").isEmpty()));
    }
  }

  @Nested
  @DisplayName("dispatch: auto and auto-upgrade")
  class DispatchAuto {

    @Test
    @DisplayName("probe with a knowledge-base match routes auto to RagAgent")
    void probeMatchGoesToRag() {
      ClusterService service = f.probe().decides("What is IDIC?", "probe").build();
      when(f.ragProbe.hasRelevantDocuments("What is IDIC?")).thenReturn(true);
      when(f.ragAgent.answer(eq("sess-p1"), eq("What is IDIC?"), any()))
          .thenReturn(
              dev.langchain4j.service.Result.<String>builder().content("rag reply").build());
      assertAll(
          () ->
              assertEquals(
                  "rag reply", service.routing().dispatch("What is IDIC?", "auto", "sess-p1")),
          () -> verifyNoInteractions(f.fastAgent));
    }

    @Test
    @DisplayName("probe without a match routes auto to FastAgent")
    void probeMissGoesToFast() {
      ClusterService service = f.probe().decides("How do I boil an egg?", "probe").build();
      when(f.fastAgent.chat("sess-p2", "How do I boil an egg?")).thenReturn("fast reply");
      assertAll(
          () ->
              assertEquals(
                  "fast reply",
                  service.routing().dispatch("How do I boil an egg?", "auto", "sess-p2")),
          () -> verifyNoInteractions(f.ragAgent));
    }

    @Test
    @DisplayName("probe on the no-hint auto-upgrade path routes to RagAgent on a match")
    void probeOnDefaultPath() {
      ClusterService service = f.probe().autoUpgrade().decides("Who was Surak?", "probe").build();
      when(f.ragProbe.hasRelevantDocuments("Who was Surak?")).thenReturn(true);
      when(f.ragAgent.answer(eq("sess-p3"), eq("Who was Surak?"), any()))
          .thenReturn(
              dev.langchain4j.service.Result.<String>builder().content("rag reply").build());
      assertEquals("rag reply", service.routing().dispatch("Who was Surak?", null, "sess-p3"));
    }

    @Test
    @DisplayName("without a RagProbe bean, probe falls back to FastAgent")
    void noProbeBeanMeansFast() {
      ClusterService service = f.autoUpgrade().decides("What is IDIC?", "probe").build();
      when(f.fastAgent.chat("sess-p4", "What is IDIC?")).thenReturn("fast reply");
      assertEquals("fast reply", service.routing().dispatch("What is IDIC?", "auto", "sess-p4"));
    }

    @Test
    @DisplayName("classifier 'brainiac' upgrades a no-hint request to StrongAgent + verification")
    void upgradesToStrong() {
      ClusterService service =
          f.autoUpgrade().verifyStrong().decides("what is entropy", "brainiac").build();
      when(f.strongAgent.chat(eq("s1"), eq("what is entropy"), any()))
          .thenReturn(strongResult("Entropy is disorder."));
      when(f.critic1Agent.verify(startsWith("s1:verify:"), anyString())).thenReturn("VERIFIED");
      assertEquals(
          "Entropy is disorder.", service.routing().dispatch("what is entropy", null, "s1"));
      verifyNoInteractions(f.fastAgent);
    }

    @Test
    @DisplayName("an unmatched model with auto-upgrade honours the classifier's specialist")
    void registryMissUpgrades() {
      ClusterService service = f.autoUpgrade().decides("write a function", "code").build();
      when(f.coderAgent.code("au2", "write a function")).thenReturn(TestTokenStream.of("code out"));
      assertEquals("code out", service.routing().dispatch("write a function", "nope", "au2"));
    }

    @Test
    @DisplayName("RAG and StrongAgent search with the joined text for a continuation")
    void agentsSearchWithJoinedText() {
      String previous = "Summariize his main JPA course";
      String prompt = "Provide me a more detailed contents of the course";
      String exchange = previous + "\nLearn Spring Data JPA\n" + prompt;
      ClusterService service =
          f.store(new SessionMemoryStore(30))
              .provider("local")
              .decides(prompt, "brainiac", true)
              .build();
      service
          .routing()
          .useClientHistory(
              "sess-c",
              List.of(
                  new ChatTurn("user", previous),
                  new ChatTurn("assistant", "Learn Spring Data JPA")));
      when(f.ragAgent.answer(eq("sess-c"), eq(prompt), any()))
          .thenReturn(
              dev.langchain4j.service.Result.<String>builder().content("rag answer").build());
      when(f.strongAgent.chat(eq("sess-c"), eq(prompt), any())).thenReturn(strongResult("strong"));

      service.routing().routeByCategory("rag", "sess-c", prompt);
      service.routing().routeByCategory("brainiac", "sess-c", prompt);

      verify(f.ragAgent)
          .answer(
              eq("sess-c"), eq(prompt), argThat(p -> exchange.equals(p.get(FollowUp.SEARCH_TEXT))));
      verify(f.strongAgent)
          .chat(
              eq("sess-c"), eq(prompt), argThat(p -> exchange.equals(p.get(FollowUp.SEARCH_TEXT))));
    }

    @Test
    @DisplayName("a source question is searched by its topic")
    void sourceQuestionSearchedByTopic() {
      ClusterService service = f.build();
      String q = "How does Memory Alpha describe the Borg Queen?";
      when(f.ragAgent.answer(eq("sid"), eq(q), any()))
          .thenReturn(dev.langchain4j.service.Result.<String>builder().content("x").build());
      service.routing().routeByCategory("rag", "sid", q);
      verify(f.ragAgent)
          .answer(
              eq("sid"), eq(q), argThat(p -> "the Borg Queen".equals(p.get(FollowUp.SEARCH_TEXT))));
    }
  }

  @Nested
  @DisplayName("streaming entry points")
  class Streaming {

    @Test
    @DisplayName("resolveStreamingCategory classifies auto and resolves aliases")
    void resolveStreamingCategory() {
      ClusterService service = f.decides("write a function to sort", "code").build();
      assertAll(
          () ->
              assertEquals(
                  "code",
                  service
                      .routing()
                      .resolveStreamingCategory("auto", "write a function to sort", null)),
          () ->
              assertEquals("plan", service.routing().resolveStreamingCategory("planner", "x", "s")),
          () -> assertNull(service.routing().resolveSpecialistCategory("auto")),
          () -> assertEquals("rag", service.routing().resolveSpecialistCategory("documents")));
    }

    @Test
    @DisplayName("streamByCategory streams rag; a null session id gets a generated one")
    void nullSessionId() {
      ClusterService service = f.build();
      when(f.ragAgent.answerStream(anyString(), eq("q"), any()))
          .thenReturn(TestTokenStream.of("a"));
      service.routing().streamByCategory("rag", null, "q", pieces::add);
      assertEquals(List.of("a"), pieces);
      verify(f.ragAgent).answerStream(argThat(id -> id != null && !id.isEmpty()), eq("q"), any());
    }

    @Test
    @DisplayName("routeByCategory answers a tool request without the agent")
    void routeByCategoryTool() throws Exception {
      ClusterService service = f.build();
      ArrayNode toolResult = new ObjectMapper().createArrayNode();
      when(f.mcpTools.findMcpTool("draw a cat")).thenReturn("generate_image");
      when(f.toolCalls.buildToolArguments(any(), any(), any(), any()))
          .thenReturn(new ObjectMapper().createObjectNode());
      when(f.mcpTools.dispatchToolCall(any(), any(), any())).thenReturn(toolResult);
      when(f.toolCalls.extractTextFromToolResult(toolResult))
          .thenReturn("Image generated successfully\nURL: http://host/img.png");
      assertTrue(service.routing().routeByCategory("code", "s", "draw a cat").contains("img.png"));
      verifyNoInteractions(f.coderAgent);
    }
  }

  @Nested
  @DisplayName("fastStreamModel")
  class FastStreamModel {

    private static final String FAST_URL = "http://fast:11434";

    private BackendEntry backendAt(String url) {
      return new BackendEntry("b", url, BackendType.OLLAMA, "fast", "", "b", "m", "120s");
    }

    @Test
    @DisplayName("null and blank hints are empty")
    void nullOrBlank() {
      ClusterService service = f.build();
      assertAll(
          () -> assertTrue(service.routing().fastStreamModel(null).isEmpty()),
          () -> assertTrue(service.routing().fastStreamModel("  ").isEmpty()));
    }

    @Test
    @DisplayName("fast and auto aliases resolve to the fast backend's default model")
    void fastAndAutoAliases() {
      ClusterService service = f.build();
      when(f.localConfig.getDefaultModelName()).thenReturn("qwen3.5:4b");
      assertAll(
          () -> assertEquals(Optional.of("qwen3.5:4b"), service.routing().fastStreamModel("fast")),
          () -> assertEquals(Optional.of("qwen3.5:4b"), service.routing().fastStreamModel("AUTO")));
    }

    @Test
    @DisplayName("other aliases are not streamed from the fast node")
    void otherAlias() {
      assertTrue(f.build().routing().fastStreamModel("coder").isEmpty());
    }

    @Test
    @DisplayName("a model served on the fast node streams as-is")
    void modelOnFastNode() {
      ClusterService service = f.build();
      when(f.localConfig.getDefaultModelUrl()).thenReturn(FAST_URL);
      when(f.backendRegistry.resolve("qwen3.5:4b")).thenReturn(List.of(backendAt(FAST_URL)));
      assertEquals(Optional.of("qwen3.5:4b"), service.routing().fastStreamModel("qwen3.5:4b"));
    }

    @Test
    @DisplayName("a model only on another node, or unknown, is empty")
    void modelElsewhereOrUnknown() {
      ClusterService service = f.build();
      when(f.localConfig.getDefaultModelUrl()).thenReturn(FAST_URL);
      when(f.backendRegistry.resolve("gpt-oss:120b"))
          .thenReturn(List.of(backendAt("http://strong:11434")));
      when(f.backendRegistry.resolve("nope")).thenReturn(List.of());
      assertAll(
          () -> assertTrue(service.routing().fastStreamModel("gpt-oss:120b").isEmpty()),
          () -> assertTrue(service.routing().fastStreamModel("nope").isEmpty()));
    }
  }

  @Nested
  @DisplayName("isKnownModel")
  class IsKnownModel {

    @Test
    @DisplayName("null and blank hints are unknown")
    void nullOrBlank() {
      ClusterService service = f.build();
      assertAll(
          () -> assertFalse(service.routing().isKnownModel(null)),
          () -> assertFalse(service.routing().isKnownModel("")));
    }

    @Test
    @DisplayName("short aliases are known without a registry lookup")
    void alias() {
      assertTrue(f.build().routing().isKnownModel("Brainiac"));
      verify(f.backendRegistry, never()).resolve(anyString());
    }

    @Test
    @DisplayName("registry models are known; unrecognised names are not")
    void registryModel() {
      ClusterService service = f.build();
      when(f.backendRegistry.resolve("gpt-oss:120b"))
          .thenReturn(List.of(ollamaBackend("strong", "gpt-oss:120b", "brainiac")));
      when(f.backendRegistry.resolve("reins-default")).thenReturn(List.of());
      assertAll(
          () -> assertTrue(service.routing().isKnownModel("gpt-oss:120b")),
          () -> assertFalse(service.routing().isKnownModel("reins-default")));
    }
  }

  @Nested
  @DisplayName("accessors and delegation")
  class Accessors {

    @Test
    @DisplayName("getShortAliases returns the static alias map")
    void getShortAliases() {
      Map<String, Role> aliases = f.build().routing().getShortAliases();
      assertAll(
          () -> assertEquals(Role.PLAN, aliases.get("planner")),
          () -> assertEquals(Role.CODE, aliases.get("coder")),
          () -> assertEquals(Role.REVIEW, aliases.get("critic")),
          () -> assertEquals(Role.REVIEW, aliases.get("review")),
          () -> assertEquals(Role.RAG, aliases.get("rag")),
          () -> assertEquals(Role.RAG, aliases.get("documents")),
          () -> assertEquals(Role.FAST, aliases.get("fast")),
          () -> assertEquals(Role.AUTO, aliases.get("auto")));
    }

    @Test
    @DisplayName("findMcpTool delegates to mcpTools")
    void mcpTools() {
      ClusterService service = f.build();
      when(f.mcpTools.findMcpTool("generate image of a cat")).thenReturn("generate_image");
      assertEquals("generate_image", service.routing().findMcpTool("generate image of a cat"));
    }

    @Test
    @DisplayName("parallelCriticReview delegates to the review route")
    void parallelCriticReview() {
      ClusterService service = f.build();
      when(f.critic1Agent.review("sid:c1", "code")).thenReturn(TestTokenStream.of("c1"));
      when(f.critic2Agent.review("sid:c2", "code")).thenReturn(TestTokenStream.of("c2"));
      String result = service.routing().parallelCriticReview("sid", "code");
      assertAll(() -> assertTrue(result.contains("c1")), () -> assertTrue(result.contains("c2")));
    }

    @Test
    @DisplayName("passthrough asks each route: apple answers what vision doesn't take")
    void passthroughApple() {
      ClusterService service = f.build();
      BackendEntry apple =
          new BackendEntry(
              "apple-defiant",
              "http://127.0.0.1:1976",
              net.blantz.airouter.registry.BackendType.OPENAI,
              "apple",
              "",
              "Apple",
              "system",
              "60s",
              0,
              4096,
              List.of("system"));
      when(f.backendRegistry.findAllByRole("apple")).thenReturn(List.of(apple));
      ObjectNode body = new ObjectMapper().createObjectNode();
      ObjectNode raw = new ObjectMapper().createObjectNode().put("object", "chat.completion");
      when(f.proxyService.forwardRawChat(body, apple, "system")).thenReturn(raw);
      assertEquals(
          Optional.of(raw),
          service.passthrough(
              ChatRequest.builder(Protocol.OPENAI, "x").model("apple").rawBody(body).build()));
    }

    @Test
    @DisplayName("passthrough delegates to the vision route; no route is asked without a body")
    void passthrough() {
      ClusterService service = f.build();
      BackendEntry vision = ollamaBackend("vision1", "qwen2.5vl:7b", "vision");
      when(f.backendRegistry.findByRole("vision")).thenReturn(Optional.of(vision));
      ObjectNode body = new ObjectMapper().createObjectNode();
      ObjectNode raw = new ObjectMapper().createObjectNode().put("object", "chat.completion");
      when(f.proxyService.forwardRawOpenAi(body, vision)).thenReturn(raw);
      assertAll(
          () ->
              assertEquals(
                  Optional.of(raw),
                  service.passthrough(
                      ChatRequest.builder(Protocol.OPENAI, "x")
                          .model("vision")
                          .rawBody(body)
                          .build())),
          () ->
              assertTrue(
                  service
                      .passthrough(ChatRequest.builder(Protocol.OPENAI, "x").rawBody(body).build())
                      .isEmpty()),
          () ->
              assertTrue(
                  service
                      .passthrough(
                          ChatRequest.builder(Protocol.OPENAI, "x").model("vision").build())
                      .isEmpty()),
          () ->
              org.mockito.Mockito.verify(f.proxyService, org.mockito.Mockito.never())
                  .forwardRawOpenAi(org.mockito.ArgumentMatchers.isNull(), any()));
    }

    @Test
    @DisplayName("useClientHistory writes the session's memory")
    void memory() {
      SessionMemoryStore store = new SessionMemoryStore(30);
      ClusterService service = f.store(store).build();
      service.routing().useClientHistory("m", List.of(new ChatTurn("user", "What is JPA?")));
      assertEquals(1, store.getMessages("m").size());
    }
  }
}
