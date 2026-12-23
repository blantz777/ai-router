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

import static net.blantz.airouter.service.RoutingFixture.plain;
import static net.blantz.airouter.service.RoutingFixture.strongResult;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import net.blantz.airouter.TestTokenStream;
import net.blantz.airouter.config.LogCapture;
import net.blantz.airouter.feedback.RequestTrace;
import net.blantz.airouter.memory.SessionMemoryStore;
import net.blantz.airouter.skills.SkillMatcher;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
@DisplayName("CategoryRouter")
class CategoryRouterTest {

  private final RoutingFixture f = new RoutingFixture();
  private final List<String> pieces = new ArrayList<>();

  /** Stubs {@code draw a cat} as an image-tool request. */
  private void imageTool() throws Exception {
    ArrayNode toolResult = new ObjectMapper().createArrayNode();
    when(f.mcpTools.findMcpTool("draw a cat")).thenReturn("generate_image");
    when(f.toolCalls.buildToolArguments(any(), any(), any(), any()))
        .thenReturn(new ObjectMapper().createObjectNode());
    when(f.mcpTools.dispatchToolCall(any(), any(), any())).thenReturn(toolResult);
    when(f.toolCalls.extractTextFromToolResult(toolResult))
        .thenReturn("Image generated successfully\nURL: http://host/img.png");
  }

  /** Runs a call as a traced request and returns the route its trace recorded. */
  private static String tracedRoute(final Runnable call) {
    final AtomicReference<String> route = new AtomicReference<>();
    RequestTrace.during(
        null,
        "s",
        "OPENAI",
        "m",
        () -> {
          call.run();
          route.set(RequestTrace.seen().route());
        });
    return route.get();
  }

  @Nested
  @DisplayName("construction")
  class Construction {

    @Test
    @DisplayName("rejects two handlers for one role, and a missing FastAgent handler")
    void invalidHandlers() {
      f.build();
      RouteHandler fast = f.router.handler("fast");
      RouteHandler plan = f.router.handler("plan");
      assertAll(
          () ->
              assertThrows(
                  IllegalArgumentException.class,
                  () ->
                      new CategoryRouter(
                          List.of(fast, fast),
                          f.tools,
                          f.resolver,
                          f.strong,
                          f.localConfig,
                          false)),
          () ->
              assertThrows(
                  IllegalArgumentException.class,
                  () ->
                      new CategoryRouter(
                          List.of(plan), f.tools, f.resolver, f.strong, f.localConfig, false)));
    }

    @Test
    @DisplayName("a role without a handler, an unknown or null category goes to FastAgent")
    void missingRoleIsFast() {
      f.build();
      RouteHandler fast = f.router.handler("fast");
      CategoryRouter onlyFast =
          new CategoryRouter(List.of(fast), f.tools, f.resolver, f.strong, f.localConfig, false);
      assertAll(
          () -> assertSame(fast, onlyFast.handler("plan")),
          () -> assertSame(fast, onlyFast.handler("auto")),
          () -> assertSame(fast, onlyFast.handler("other")),
          () -> assertSame(fast, onlyFast.handler(null)));
    }
  }

  @Nested
  @DisplayName("route")
  class Route {

    @Test
    @DisplayName("unknown category falls back to fastAgent")
    void unknownCategory() {
      f.build();
      when(f.fastAgent.chat("sid", "hello")).thenReturn("fast out");
      assertEquals("fast out", f.router.route(plain("hello", "sid"), "other", "sid", "hello"));
    }

    @Test
    @DisplayName("the request's trace records the category that answered")
    void theTraceRecordsTheCategory() {
      f.build();
      when(f.coderAgent.code("s", "q")).thenReturn(TestTokenStream.of("code out"));
      final String[] answer = new String[1];
      assertAll(
          () ->
              assertEquals(
                  "code",
                  tracedRoute(() -> answer[0] = f.router.route(plain("q", "s"), "code", "s", "q"))),
          () -> assertEquals("code out", answer[0]));
    }

    @Test
    @DisplayName("a matching skill's instructions reach the agent")
    void skillsInjected() {
      f.build();
      SkillMatcher skills = mock(SkillMatcher.class);
      when(skills.inject("hello")).thenReturn("hello + skill");
      f.router.setSkillMatcher(skills);
      when(f.fastAgent.chat("sid", "hello + skill")).thenReturn("fast out");
      assertAll(
          () ->
              assertEquals(
                  "fast out", f.router.route(plain("hello", "sid"), "other", "sid", "hello")),
          () -> assertEquals("hello + skill", f.router.withSkills("hello")));
    }

    @Test
    @DisplayName("remembered facts follow the skills, matched on the prompt alone (Ai-router#15)")
    void durableFacts() {
      f.build();
      SkillMatcher skills = mock(SkillMatcher.class);
      when(skills.inject("hello")).thenReturn("hello + skill");
      f.router.setSkillMatcher(skills);
      net.blantz.airouter.memory.DurableMemory durable =
          mock(net.blantz.airouter.memory.DurableMemory.class);
      when(durable.block("hello")).thenReturn(" + facts");
      f.router.setDurableMemory(durable);
      assertEquals("hello + skill + facts", f.router.withSkills("hello"));
    }

    @Test
    @DisplayName("a prompt answered by an MCP tool never reaches the category's agent")
    void toolAnswers() throws Exception {
      f.build();
      imageTool();
      RouteDecision d = f.resolver.resolve("draw a cat", null, "sid");
      assertTrue(f.router.route(d, "plan", "sid", "draw a cat").contains("http://host/img.png"));
      verifyNoInteractions(f.plannerAgent);
    }

    @Test
    @DisplayName("a context-matched tool answers a brainiac follow-up")
    void contextMatchAnswersBrainiac() throws Exception {
      SessionMemoryStore store = new SessionMemoryStore(30);
      f.store(store).build();
      f.memory.recordToMemory("what is the weather in new york?", "# Weather", "sess-ctx");
      when(f.mcpTools.findMcpTool("what about in Tampa?")).thenReturn(null);
      when(f.mcpTools.findMcpTool("what is the weather in new york?\nwhat about in Tampa?"))
          .thenReturn("get_weather_forecast");
      ArrayNode toolResult = new ObjectMapper().createArrayNode();
      when(f.toolCalls.buildToolArguments(any(), any(), eq("get_weather_forecast"), any()))
          .thenReturn(new ObjectMapper().createObjectNode().put("location", "Tampa"));
      when(f.mcpTools.dispatchToolCall(eq("get_weather_forecast"), any(), eq("sess-ctx")))
          .thenReturn(toolResult);
      when(f.toolCalls.extractTextFromToolResult(any())).thenReturn("Tampa weather data");
      when(f.fastAgent.chat(eq("sess-ctx"), anyString())).thenReturn("It is sunny in Tampa.");

      assertEquals(
          "It is sunny in Tampa.",
          f.service.routing().routeByCategory("brainiac", "sess-ctx", "what about in Tampa?"));
      verifyNoInteractions(f.strongAgent);
    }
  }

  @Nested
  @DisplayName("stream")
  class Stream {

    @Test
    @DisplayName("rag streams each piece; nothing else is called")
    void ragStreams() {
      f.build();
      when(f.ragAgent.answerStream(eq("sid"), eq("q"), any()))
          .thenReturn(TestTokenStream.of("a", "b"));
      f.router.stream(plain("q", "sid"), "rag", "sid", "q", pieces::add);
      assertEquals(List.of("a", "b"), pieces);
    }

    @Test
    @DisplayName("a streaming handler gets the prompt with skill instructions")
    void ragStreamsWithSkills() {
      f.build();
      SkillMatcher skills = mock(SkillMatcher.class);
      when(skills.inject("q")).thenReturn("q + skill");
      f.router.setSkillMatcher(skills);
      when(f.ragAgent.answerStream(eq("sid"), eq("q + skill"), any()))
          .thenReturn(TestTokenStream.of("a"));
      f.router.stream(plain("q", "sid"), "rag", "sid", "q", pieces::add);
      assertEquals(List.of("a"), pieces);
    }

    @Test
    @DisplayName("other categories go through route as one piece")
    void otherCategoryIsOnePiece() {
      f.build();
      when(f.fastAgent.chat("sid", "task")).thenReturn("fast out");
      f.router.stream(plain("task", "sid"), "fast", "sid", "task", pieces::add);
      assertAll(
          () -> assertEquals(List.of("fast out"), pieces), () -> verifyNoInteractions(f.ragAgent));
    }

    @Test
    @DisplayName("a prompt answered by an MCP tool arrives as one piece, without RagAgent")
    void toolResultIsOnePiece() throws Exception {
      f.build();
      imageTool();
      f.router.stream(
          f.resolver.resolve("draw a cat", null, "sid"), "rag", "sid", "draw a cat", pieces::add);
      assertAll(
          () -> assertEquals(1, pieces.size()),
          () -> assertTrue(pieces.get(0).contains("http://host/img.png")),
          () -> verifyNoInteractions(f.ragAgent));
    }

    @Test
    @DisplayName("brainiac on a cloud provider is not streamed")
    void cloudBrainiacNotStreamed() {
      f.build();
      when(f.strongAgent.chat(eq("cl"), eq("q"), any())).thenReturn(strongResult("whole"));
      f.router.stream(plain("q", "cl"), "brainiac", "cl", "q", pieces::add);
      assertEquals(List.of("whole"), pieces);
      verify(f.strongAgent, never()).chatStream(anyString(), anyString(), any());
    }

    @Test
    @DisplayName("a local brainiac streams")
    void localBrainiacStreams() {
      f.provider("local").build();
      when(f.strongAgent.chatStream(eq("st"), eq("q"), any()))
          .thenReturn(TestTokenStream.of("Six ", "modules."));
      f.router.stream(plain("q", "st"), "brainiac", "st", "q", pieces::add);
      assertEquals(List.of("Six ", "modules."), pieces);
    }
  }

  @Nested
  @DisplayName("RAG with nothing left after reranking")
  class RagNothingFound {

    private final List<String> pieces = new ArrayList<>();

    private List<dev.langchain4j.rag.content.Content> noMatch() {
      return List.of(
          dev.langchain4j.rag.content.Content.from(
              net.blantz.airouter.rag.RagSources.NO_MATCHING_DOCUMENTS));
    }

    @Test
    @DisplayName("a streamed RAG miss is answered and traced as brainiac, no RAG text shown")
    void streamGoesToStrong() {
      f.provider("local").build();
      when(f.ragAgent.answerStream(eq("s"), eq("What is JPA"), any()))
          .thenReturn(TestTokenStream.grounded(noMatch(), List.of(), "No document matched."));
      when(f.strongAgent.chatStream(eq("s"), eq("What is JPA"), any()))
          .thenReturn(TestTokenStream.of("JPA is ", "the Java Persistence API."));
      // Feedback on the answer must name the route that wrote it, which is no longer rag.
      assertEquals(
          "brainiac",
          tracedRoute(
              () ->
                  f.router.stream(
                      plain("What is JPA", "s"), "rag", "s", "What is JPA", pieces::add)));
      assertEquals(List.of("JPA is ", "the Java Persistence API."), pieces);
    }

    @Test
    @DisplayName("a whole RAG answer goes on to StrongAgent")
    void answerGoesToStrong() {
      f.build();
      when(f.ragAgent.answer(eq("s"), eq("What is JPA"), any()))
          .thenReturn(
              dev.langchain4j.service.Result.<String>builder()
                  .content("No document matched.")
                  .sources(noMatch())
                  .build());
      when(f.strongAgent.chat(eq("s"), eq("What is JPA"), any()))
          .thenReturn(strongResult("JPA is the Java Persistence API."));
      assertEquals(
          "JPA is the Java Persistence API.",
          f.router.route(plain("What is JPA", "s"), "rag", "s", "What is JPA"));
    }

    @Test
    @DisplayName("StrongAgent is told not to search the knowledge base again")
    void strongSkipsTheSecondSearch() {
      f.provider("local").build();
      when(f.ragAgent.answerStream(eq("s"), eq("What is JPA"), any()))
          .thenReturn(TestTokenStream.grounded(noMatch(), List.of(), "No document matched."));
      when(f.strongAgent.chatStream(eq("s"), eq("What is JPA"), any()))
          .thenReturn(TestTokenStream.of("JPA."));
      f.router.stream(plain("What is JPA", "s"), "rag", "s", "What is JPA", pieces::add);
      verify(f.strongAgent)
          .chatStream(
              eq("s"),
              eq("What is JPA"),
              argThat(
                  p ->
                      Boolean.TRUE.equals(
                          p.get(net.blantz.airouter.classifier.FollowUp.NO_RETRIEVAL))));
    }

    @Test
    @DisplayName("an explicit rag request keeps its answer, even when nothing matched")
    void explicitRagKeepsItsAnswer() {
      f.provider("local").build();
      when(f.ragAgent.answerStream(eq("s"), eq("What is JPA"), any()))
          .thenReturn(TestTokenStream.grounded(noMatch(), List.of(), "No document matched."));
      final RouteDecision explicit = f.resolver.resolve("What is JPA", "rag", "s");
      f.router.stream(explicit, "rag", "s", "What is JPA", pieces::add);
      assertEquals(List.of("No document matched."), pieces);
      verifyNoInteractions(f.strongAgent);
      when(f.ragAgent.answer(eq("s"), eq("What is JPA"), any()))
          .thenReturn(
              dev.langchain4j.service.Result.<String>builder()
                  .content("No document matched.")
                  .sources(noMatch())
                  .build());
      assertEquals("No document matched.", f.router.route(explicit, "rag", "s", "What is JPA"));
    }

    @Test
    @DisplayName("found chunks still answer from the knowledge base")
    void foundChunksAnswer() {
      f.provider("local").build();
      when(f.ragAgent.answerStream(eq("s"), eq("What is IDIC?"), any()))
          .thenReturn(
              TestTokenStream.grounded(
                  List.of(dev.langchain4j.rag.content.Content.from("IDIC is a Vulcan idea.")),
                  List.of(),
                  "Infinite Diversity."));
      f.router.stream(plain("What is IDIC?", "s"), "rag", "s", "What is IDIC?", pieces::add);
      assertEquals("Infinite Diversity.", pieces.get(0));
      verifyNoInteractions(f.strongAgent);
    }

    @Test
    @DisplayName("a stream that fails for another reason still fails")
    void otherFailureRethrown() {
      f.provider("local").build();
      when(f.ragAgent.answerStream(eq("s"), eq("q"), any()))
          .thenReturn(TestTokenStream.failing(new RuntimeException("boom")));
      assertThrows(
          IllegalStateException.class,
          () -> f.router.stream(plain("q", "s"), "rag", "s", "q", pieces::add));
    }

    @Test
    @DisplayName("nothingFound: only the no-match note; an empty or missing list isn't")
    void nothingFound() {
      assertAll(
          () -> assertTrue(RagRouteHandler.nothingFound(noMatch())),
          () -> assertFalse(RagRouteHandler.nothingFound(List.of())),
          () -> assertFalse(RagRouteHandler.nothingFound(null)),
          () ->
              assertFalse(
                  RagRouteHandler.nothingFound(
                      List.of(dev.langchain4j.rag.content.Content.from("a chunk")))));
    }
  }

  @Nested
  @DisplayName("fastOrStrong (the default route)")
  class FastOrStrong {

    @Test
    @DisplayName("without auto-upgrade, FastAgent answers without classifying")
    void noUpgrade() {
      f.build();
      when(f.localConfig.getDefaultModelName()).thenReturn("qwen3.5:4b");
      when(f.fastAgent.chat("s", "complex prompt")).thenReturn("fast");
      assertEquals(
          "fast", f.router.fastOrStrong(plain("complex prompt", "s"), "s", "complex prompt"));
      verify(f.classifier, never()).announce(any());
    }

    /**
     * The fixture's router rebuilt over the given keyword-tool step and brainiac handler, so a test
     * can watch them while everything behind them stays real.
     */
    private CategoryRouter upgradingRouter(
        final KeywordToolDispatcher tools, final RouteHandler brainiac) {
      return new CategoryRouter(
          List.of(f.router.handler("fast"), brainiac, f.router.handler("code")),
          tools,
          f.resolver,
          f.strong,
          f.localConfig,
          true);
    }

    @Test
    @DisplayName("classifier 'brainiac' upgrades straight to StrongAgent: one tool step, no route")
    void upgradesToStrong() {
      f.autoUpgrade().decides("complex prompt", "brainiac").build();
      when(f.strongAgent.chat(eq("s"), eq("complex prompt"), any()))
          .thenReturn(strongResult("strong reply"));
      KeywordToolDispatcher tools = spy(f.tools);
      RouteHandler brainiac = spy(f.router.handler("brainiac"));
      RouteDecision d = f.resolver.resolve("complex prompt", null, "s");
      assertEquals(
          "strong reply", upgradingRouter(tools, brainiac).fastOrStrong(d, "s", "complex prompt"));
      verifyNoInteractions(f.fastAgent);
      // The answer doesn't go round through the category route, which would run the tool step
      // (a pending confirmation, a keyword match) a second time for one request.
      verify(brainiac, never()).answer(any(), anyString(), anyString());
      verify(tools, times(1)).toolStep(any(), anyString(), anyString());
    }

    @Test
    @DisplayName("classifier specialist category is honoured (code)")
    void upgradesToSpecialist() {
      f.autoUpgrade().decides("write a function", "code").build();
      when(f.coderAgent.code("s", "write a function")).thenReturn(TestTokenStream.of("code out"));
      RouteDecision d = f.resolver.resolve("write a function", null, "s");
      assertEquals("code out", f.router.fastOrStrong(d, "s", "write a function"));
    }

    @Test
    @DisplayName("classifier 'fast' stays on FastAgent: one tool step, traced as fast")
    void staysFast() {
      f.autoUpgrade().decides("hello there", "fast").build();
      when(f.localConfig.getDefaultModelName()).thenReturn("qwen2.5:7b");
      when(f.fastAgent.chat("s", "hello there")).thenReturn("fast reply");
      KeywordToolDispatcher tools = spy(f.tools);
      CategoryRouter router = upgradingRouter(tools, f.router.handler("brainiac"));
      RouteDecision d = f.resolver.resolve("hello there", null, "s");
      final String[] answer = new String[1];
      assertEquals(
          "fast", tracedRoute(() -> answer[0] = router.fastOrStrong(d, "s", "hello there")));
      assertEquals("fast reply", answer[0]);
      verifyNoInteractions(f.strongAgent);
      verify(tools, times(1)).toolStep(any(), anyString(), anyString());
    }
  }

  @Nested
  @DisplayName("fast (FastAgent after the tool step)")
  class Fast {

    @Test
    @DisplayName("a prompt answered by an MCP tool never reaches FastAgent")
    void aToolAnswerNeverReachesFastAgent() throws Exception {
      f.build();
      imageTool();
      RouteDecision d = f.resolver.resolve("draw a cat", null, "sid");
      assertTrue(f.router.fast(d, "sid", "draw a cat").contains("http://host/img.png"));
      verifyNoInteractions(f.fastAgent);
    }
  }

  @Nested
  @DisplayName("what it logs")
  class Logging {

    private List<dev.langchain4j.rag.content.Content> noMatch() {
      return List.of(
          dev.langchain4j.rag.content.Content.from(
              net.blantz.airouter.rag.RagSources.NO_MATCHING_DOCUMENTS));
    }

    private long elapsedMs(final List<String> lines, final String marker) {
      return lines.stream()
          .filter(l -> l.contains(marker))
          .map(l -> l.replaceAll(".* in (\\d+)ms.*", "$1"))
          .mapToLong(Long::parseLong)
          .findFirst()
          .orElseThrow();
    }

    @Test
    @DisplayName("a whole answer logs the milliseconds it took, not a sum of two clocks")
    void routeLogsItsDuration() {
      f.build();
      when(f.fastAgent.chat("s", "hello")).thenReturn("fast out");
      try (LogCapture log = new LogCapture(CategoryRouter.class)) {
        f.router.route(plain("hello", "s"), "other", "s", "hello");
        assertTrue(elapsedMs(log.lines(), "completed in") < 10_000);
      }
    }

    @Test
    @DisplayName("a streamed answer logs the milliseconds it took")
    void streamLogsItsDuration() {
      f.build();
      when(f.ragAgent.answerStream(eq("sid"), eq("q"), any())).thenReturn(TestTokenStream.of("a"));
      try (LogCapture log = new LogCapture(CategoryRouter.class)) {
        f.router.stream(plain("q", "sid"), "rag", "sid", "q", pieces::add);
        assertTrue(elapsedMs(log.lines(), "(streamed)") < 10_000);
      }
    }

    @Test
    @DisplayName("a RAG miss says so, whole or streamed")
    void aRagMissIsLogged() {
      f.provider("local").build();
      when(f.ragAgent.answerStream(eq("s"), eq("What is JPA"), any()))
          .thenReturn(TestTokenStream.grounded(noMatch(), List.of(), "No document matched."));
      when(f.strongAgent.chatStream(eq("s"), eq("What is JPA"), any()))
          .thenReturn(TestTokenStream.of("JPA."));
      when(f.ragAgent.answer(eq("s2"), eq("What is JPA"), any()))
          .thenReturn(
              dev.langchain4j.service.Result.<String>builder()
                  .content("No document matched.")
                  .sources(noMatch())
                  .build());
      when(f.strongAgent.chat(eq("s2"), eq("What is JPA"), any())).thenReturn(strongResult("JPA."));
      try (LogCapture log = new LogCapture(CategoryRouter.class)) {
        f.router.stream(plain("What is JPA", "s"), "rag", "s", "What is JPA", pieces::add);
        f.router.route(plain("What is JPA", "s2"), "rag", "s2", "What is JPA");
        assertEquals(
            2,
            log.lines().stream()
                .filter(l -> l.contains("RAG found nothing after reranking"))
                .count());
      }
    }
  }
}
