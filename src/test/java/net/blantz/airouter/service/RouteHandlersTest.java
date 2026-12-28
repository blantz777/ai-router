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
import static net.blantz.airouter.service.RoutingFixture.plain;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import net.blantz.airouter.TestTokenStream;
import net.blantz.airouter.registry.BackendEntry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
@DisplayName("RouteHandler implementations")
class RouteHandlersTest {

  private final RoutingFixture f = new RoutingFixture();
  private final List<String> pieces = new ArrayList<>();

  @BeforeEach
  void setUp() {
    f.build();
  }

  private String answer(String category, String sid, String prompt) {
    return f.router.handler(category).answer(plain(prompt, sid), sid, prompt);
  }

  @Nested
  @DisplayName("agents")
  class Agents {

    @Test
    @DisplayName("code calls coderAgent and collects its stream")
    void codeCategory() {
      when(f.coderAgent.code("sid", "spec")).thenReturn(TestTokenStream.of("code ", "out"));
      assertEquals("code out", answer("code", "sid", "spec"));
    }

    @Test
    @DisplayName("plan calls plannerAgent")
    void planCategory() {
      when(f.plannerAgent.plan("sid", "task")).thenReturn("plan out");
      assertEquals("plan out", answer("plan", "sid", "task"));
    }

    @Test
    @DisplayName("fast calls fastAgent")
    void fastCategory() {
      when(f.fastAgent.chat("sid", "hello")).thenReturn("fast out");
      assertEquals("fast out", answer("fast", "sid", "hello"));
    }

    @Test
    @DisplayName("non-streaming handlers stream their answer as one piece")
    void defaultStreamIsOnePiece() {
      when(f.fastAgent.chat("sid", "hi")).thenReturn("fast out");
      RouteHandler fast = f.router.handler("fast");
      fast.stream(plain("hi", "sid"), "sid", "hi", pieces::add);
      assertAll(() -> assertFalse(fast.streams()), () -> assertEquals(List.of("fast out"), pieces));
    }

    @Test
    @DisplayName("code streams each piece from CoderAgent.code")
    void codeStreams() {
      when(f.coderAgent.code("sid", "spec")).thenReturn(TestTokenStream.of("code ", "out"));
      RouteHandler code = f.router.handler("code");
      code.stream(plain("spec", "sid"), "sid", "spec", pieces::add);
      assertAll(
          () -> assertTrue(code.streams()), () -> assertEquals(List.of("code ", "out"), pieces));
    }

    @Test
    @DisplayName("plan streams each piece from PlannerAgent.planStream")
    void planStreams() {
      when(f.plannerAgent.planStream("sid", "task")).thenReturn(TestTokenStream.of("1. ", "do"));
      RouteHandler plan = f.router.handler("plan");
      plan.stream(plain("task", "sid"), "sid", "task", pieces::add);
      assertAll(() -> assertTrue(plan.streams()), () -> assertEquals(List.of("1. ", "do"), pieces));
    }

    @Test
    @DisplayName("labels name what answers each category")
    void labels() {
      assertAll(
          () -> assertEquals("PlannerAgent", f.router.handler("plan").label()),
          () -> assertEquals("CoderAgent", f.router.handler("code").label()),
          () -> assertEquals("Critic1+2 (parallel)", f.router.handler("review").label()),
          () -> assertEquals("RagAgent", f.router.handler("rag").label()),
          () -> assertEquals("StrongAgent (via groq)", f.router.handler("brainiac").label()),
          () -> assertEquals("Vision (raw passthrough)", f.router.handler("vision").label()),
          () -> assertEquals("GroqService (direct)", f.router.handler("groq").label()),
          () -> assertEquals("GeminiCloudService (direct)", f.router.handler("gemini").label()),
          () ->
              assertEquals("AnthropicCloudService (direct)", f.router.handler("anthropic").label()),
          () -> assertEquals("FastAgent", f.router.handler("other").label()));
    }
  }

  @Nested
  @DisplayName("rag")
  class Rag {

    @Test
    @DisplayName("answers with the decision's search parameters")
    void ragCategory() {
      when(f.ragAgent.answer(eq("sid"), eq("q"), any()))
          .thenReturn(dev.langchain4j.service.Result.<String>builder().content("rag out").build());
      assertEquals("rag out", answer("rag", "sid", "q"));
    }

    @Test
    @DisplayName("streams each piece from RagAgent.answerStream, in order")
    void ragStreamsPieces() {
      when(f.ragAgent.answerStream(eq("sid"), eq("What is IDIC?"), any()))
          .thenReturn(TestTokenStream.of("Infinite ", "Diversity"));
      RouteHandler rag = f.router.handler("rag");
      rag.stream(plain("What is IDIC?", "sid"), "sid", "What is IDIC?", pieces::add);
      assertAll(
          () -> assertTrue(rag.streams()),
          () -> assertEquals(List.of("Infinite ", "Diversity"), pieces),
          () -> verify(f.ragAgent, never()).answer(anyString(), anyString(), any()));
    }

    @Test
    @DisplayName("ends the answer with the documents it drew on, streamed or not (Ai-router#23)")
    void ragSources() {
      final dev.langchain4j.rag.content.Content doc =
          dev.langchain4j.rag.content.Content.from(
              dev.langchain4j.data.segment.TextSegment.from(
                  "IDIC means…",
                  dev.langchain4j.data.document.Metadata.from(
                      java.util.Map.of("path", "memory-alpha/IDIC.md", "source", "memory-alpha"))));
      when(f.ragAgent.answer(eq("sid"), eq("q"), any()))
          .thenReturn(
              dev.langchain4j.service.Result.<String>builder()
                  .content("Infinite Diversity")
                  .sources(List.of(doc))
                  .build());
      assertEquals(
          "Infinite Diversity\n\n**Sources:** IDIC (memory-alpha)", answer("rag", "sid", "q"));
      when(f.ragAgent.answerStream(eq("sid"), eq("q"), any()))
          .thenReturn(net.blantz.airouter.TestTokenStream.grounded(List.of(doc), List.of(), "A"));
      f.router.handler("rag").stream(plain("q", "sid"), "sid", "q", pieces::add);
      assertEquals(List.of("A", "\n\n**Sources:** IDIC (memory-alpha)"), pieces);
    }

    @Test
    @DisplayName("a stream error surfaces as IllegalStateException")
    void streamError() {
      when(f.ragAgent.answerStream(eq("sid"), eq("q"), any()))
          .thenReturn(TestTokenStream.failing(new RuntimeException("ollama down")));
      IllegalStateException e =
          assertThrows(
              IllegalStateException.class,
              () -> f.router.handler("rag").stream(plain("q", "sid"), "sid", "q", pieces::add));
      assertTrue(e.getMessage().contains("ollama down"));
    }

    @Test
    @DisplayName("an interrupted wait surfaces as IllegalStateException and keeps the flag")
    void interrupted() {
      when(f.ragAgent.answerStream(eq("sid"), eq("q"), any()))
          .thenReturn(TestTokenStream.pending());
      Thread.currentThread().interrupt();
      try {
        assertThrows(
            IllegalStateException.class,
            () -> f.router.handler("rag").stream(plain("q", "sid"), "sid", "q", pieces::add));
        assertTrue(Thread.currentThread().isInterrupted());
      } finally {
        Thread.interrupted();
      }
    }
  }

  @Nested
  @DisplayName("review")
  class Review {

    @Test
    @DisplayName("calls both critics on their own memory ids")
    void reviewCategory() {
      when(f.critic1Agent.review("sid:c1", "code")).thenReturn(TestTokenStream.of("c1"));
      when(f.critic2Agent.review("sid:c2", "code")).thenReturn(TestTokenStream.of("c2"));
      String result = answer("review", "sid", "code");
      assertAll(() -> assertTrue(result.contains("c1")), () -> assertTrue(result.contains("c2")));
    }

    @Test
    @DisplayName("merges critic1 and critic2 outputs into markdown report")
    void mergesOutputs() {
      when(f.critic1Agent.review("sid:c1", "code"))
          .thenReturn(TestTokenStream.of("correctness feedback"));
      when(f.critic2Agent.review("sid:c2", "code"))
          .thenReturn(TestTokenStream.of("design feedback"));
      String result = f.review.parallelCriticReview("sid", "code");
      assertAll(
          () -> assertTrue(result.contains("Critic 1")),
          () -> assertTrue(result.contains("correctness feedback")),
          () -> assertTrue(result.contains("Critic 2")),
          () -> assertTrue(result.contains("design feedback")));
    }

    @Test
    @DisplayName("a failing critic yields a note in its section; the other critic still reports")
    void failingCriticYieldsNote() {
      when(f.critic1Agent.review("sid:c1", "code")).thenThrow(new RuntimeException("boom"));
      when(f.critic2Agent.review("sid:c2", "code"))
          .thenReturn(TestTokenStream.of("design feedback"));
      String result = f.review.parallelCriticReview("sid", "code");
      assertAll(
          () -> assertTrue(result.contains("_Critic 1 could not complete this review._")),
          () -> assertTrue(result.contains("design feedback")));
    }

    @Test
    @DisplayName("streams critic 1 live, then critic 2 whole: the same text as the answer")
    void reviewStreams() {
      when(f.critic1Agent.review("sid:c1", "code")).thenReturn(TestTokenStream.of("bug ", "here"));
      when(f.critic2Agent.review("sid:c2", "code")).thenReturn(TestTokenStream.of("design"));
      RouteHandler review = f.router.handler("review");
      review.stream(plain("code", "sid"), "sid", "code", pieces::add);
      when(f.critic1Agent.review("sid:c1", "code")).thenReturn(TestTokenStream.of("bug here"));
      when(f.critic2Agent.review("sid:c2", "code")).thenReturn(TestTokenStream.of("design"));
      assertAll(
          () -> assertTrue(review.streams()),
          () -> assertEquals(4, pieces.size()),
          () -> assertEquals("## Critic 1 — Correctness & Bug Review\n\n", pieces.get(0)),
          () -> assertEquals("bug ", pieces.get(1)),
          () ->
              assertTrue(pieces.get(3).contains("## Critic 2") && pieces.get(3).contains("design")),
          () -> assertEquals(answer("review", "sid", "code"), String.join("", pieces)));
    }

    @Test
    @DisplayName("a critic 1 failure while streaming becomes its note; critic 2 still reports")
    void reviewStreamCritic1Fails() {
      when(f.critic1Agent.review("sid:c1", "code")).thenThrow(new RuntimeException("boom"));
      when(f.critic2Agent.review("sid:c2", "code")).thenReturn(TestTokenStream.of("design"));
      f.router.handler("review").stream(plain("code", "sid"), "sid", "code", pieces::add);
      final String all = String.join("", pieces);
      assertAll(
          () -> assertTrue(all.contains("_Critic 1 could not complete this review._")),
          () -> assertTrue(all.contains("design")));
    }

    @Test
    @DisplayName("critic 2 failing yields its own note")
    void failingCritic2YieldsNote() {
      when(f.critic1Agent.review("sid:c1", "code")).thenReturn(TestTokenStream.of("ok"));
      when(f.critic2Agent.review("sid:c2", "code")).thenThrow(new RuntimeException("boom"));
      String result = f.review.parallelCriticReview("sid", "code");
      assertAll(
          () -> assertTrue(result.contains("ok")),
          () -> assertTrue(result.contains("_Critic 2 could not complete this review._")));
    }
  }

  @Nested
  @DisplayName("strong")
  class Strong {

    @Test
    @DisplayName("brainiac answers through StrongAnswerService and streams only locally")
    void strongCategory() {
      when(f.strongAgent.chat(eq("sid"), eq("deep question"), any()))
          .thenReturn(RoutingFixture.strongResult("strong out"));
      assertAll(
          () -> assertEquals("strong out", answer("brainiac", "sid", "deep question")),
          () -> assertFalse(f.router.handler("brainiac").streams()));
    }

    @Test
    @DisplayName("a local brainiac streams through StrongAnswerService")
    void localStreams() {
      RoutingFixture local = new RoutingFixture().provider("local");
      local.build();
      when(local.strongAgent.chatStream(eq("s"), eq("q"), any()))
          .thenReturn(TestTokenStream.of("A"));
      RouteHandler strong = local.router.handler("brainiac");
      strong.stream(plain("q", "s"), "s", "q", pieces::add);
      assertAll(() -> assertTrue(strong.streams()), () -> assertEquals(List.of("A"), pieces));
    }
  }

  @Nested
  @DisplayName("cloud providers")
  class Cloud {

    @Test
    @DisplayName("groq calls GroqService directly when enabled")
    void groqCategoryDirect() {
      RoutingFixture g = new RoutingFixture().groq();
      g.build();
      when(g.groqMock.isEnabled()).thenReturn(true);
      when(g.groqMock.generate("hi", "sid")).thenReturn("groq direct answer");
      assertEquals(
          "groq direct answer", g.router.handler("groq").answer(plain("hi", "sid"), "sid", "hi"));
    }

    @Test
    @DisplayName("groq throws when not configured, naming the key")
    void groqCategoryThrowsWhenDisabled() {
      IllegalStateException e =
          assertThrows(IllegalStateException.class, () -> answer("groq", "sid", "hi"));
      assertEquals(
          "The 'groq' model requires GROQ_API_KEY to be configured on the router.", e.getMessage());
      RoutingFixture g = new RoutingFixture().groq();
      g.build();
      assertThrows(
          IllegalStateException.class,
          () -> g.router.handler("groq").answer(plain("hi", "sid"), "sid", "hi"));
    }

    @Test
    @DisplayName("gemini calls GeminiCloudService directly when enabled")
    void geminiCategoryDirect() {
      when(f.gemini.isEnabled()).thenReturn(true);
      when(f.gemini.generate("hi", "sid")).thenReturn("gemini direct answer");
      assertEquals("gemini direct answer", answer("gemini", "sid", "hi"));
    }

    @Test
    @DisplayName("gemini throws when disabled or missing")
    void geminiCategoryThrowsWhenDisabled() {
      when(f.gemini.isEnabled()).thenReturn(false);
      assertThrows(IllegalStateException.class, () -> answer("gemini", "sid", "hi"));
      RoutingFixture none = new RoutingFixture().noClouds();
      none.build();
      assertThrows(
          IllegalStateException.class,
          () -> none.router.handler("gemini").answer(plain("hi", "s"), "s", "hi"));
    }

    @Test
    @DisplayName("openrouter calls OpenRouterService directly when enabled")
    void openRouterCategoryDirect() {
      when(f.openRouter.isEnabled()).thenReturn(true);
      when(f.openRouter.generate("hi", "sid")).thenReturn("openrouter direct answer");
      assertEquals("openrouter direct answer", answer("openrouter", "sid", "hi"));
    }

    @Test
    @DisplayName("openrouter throws when disabled or missing, naming the key")
    void openRouterCategoryThrowsWhenDisabled() {
      when(f.openRouter.isEnabled()).thenReturn(false);
      assertEquals(
          "The 'openrouter' model requires openrouter.api-key to be configured on the router.",
          assertThrows(IllegalStateException.class, () -> answer("openrouter", "sid", "hi"))
              .getMessage());
      RoutingFixture none = new RoutingFixture().noClouds();
      none.build();
      assertThrows(
          IllegalStateException.class,
          () -> none.router.handler("openrouter").answer(plain("hi", "s"), "s", "hi"));
    }

    @Test
    @DisplayName("anthropic calls AnthropicCloudService directly when enabled")
    void anthropicCategoryDirect() {
      when(f.anthropic.isEnabled()).thenReturn(true);
      when(f.anthropic.generate("hi", "sid")).thenReturn("anthropic direct answer");
      assertEquals("anthropic direct answer", answer("anthropic", "sid", "hi"));
    }

    @Test
    @DisplayName("anthropic throws when disabled or missing")
    void anthropicCategoryThrowsWhenDisabled() {
      when(f.anthropic.isEnabled()).thenReturn(false);
      assertThrows(IllegalStateException.class, () -> answer("anthropic", "sid", "hi"));
      RoutingFixture none = new RoutingFixture().noClouds();
      none.build();
      assertThrows(
          IllegalStateException.class,
          () -> none.router.handler("anthropic").answer(plain("hi", "s"), "s", "hi"));
    }
  }

  @Nested
  @DisplayName("vision")
  class Vision {

    @Test
    @DisplayName("the text route throws — text-only path cannot carry images")
    void visionCategoryThrows() {
      assertThrows(
          UnsupportedOperationException.class,
          () -> answer("vision", "sid", "describe this image"));
    }

    @Test
    @DisplayName("passthrough is empty for a null or non-vision hint")
    void nonVision() {
      ObjectNode body = new ObjectMapper().createObjectNode();
      assertAll(
          () -> assertTrue(f.vision.passthrough(body, null).isEmpty()),
          () -> assertTrue(f.vision.passthrough(body, "fast").isEmpty()));
    }

    @Test
    @DisplayName("passthrough is empty when no healthy vision backend is configured")
    void noVisionBackend() {
      when(f.backendRegistry.findByRole("vision")).thenReturn(Optional.empty());
      assertTrue(f.vision.passthrough(new ObjectMapper().createObjectNode(), "vision").isEmpty());
    }

    @Test
    @DisplayName("passthrough forwards to the vision backend and returns its raw response")
    void forwardsToVisionBackend() {
      BackendEntry vision = ollamaBackend("vision1", "qwen2.5vl:7b", "vision");
      when(f.backendRegistry.findByRole("vision")).thenReturn(Optional.of(vision));
      ObjectNode requestBody = new ObjectMapper().createObjectNode();
      ObjectNode rawResponse =
          new ObjectMapper().createObjectNode().put("object", "chat.completion");
      when(f.proxyService.forwardRawOpenAi(requestBody, vision)).thenReturn(rawResponse);
      assertEquals(Optional.of(rawResponse), f.vision.passthrough(requestBody, "Vision"));
    }
  }
}
