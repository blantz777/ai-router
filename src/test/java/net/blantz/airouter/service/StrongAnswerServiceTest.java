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

import dev.langchain4j.rag.content.Content;
import dev.langchain4j.service.Result;
import dev.langchain4j.service.tool.ToolExecution;
import java.util.ArrayList;
import java.util.List;
import net.blantz.airouter.TestTokenStream;
import net.blantz.airouter.config.LogCapture;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
@DisplayName("StrongAnswerService")
class StrongAnswerServiceTest {

  private final RoutingFixture f = new RoutingFixture();
  private final List<String> pieces = new ArrayList<>();

  private String generate(String sid) {
    return f.strong.generate(plain("hi", sid), sid, "hi");
  }

  /** None of these providers was asked for an answer (a chain reads their names when built). */
  private static void noCloudAnswer(final net.blantz.airouter.cloud.CloudModel... models) {
    for (final net.blantz.airouter.cloud.CloudModel model : models) {
      verify(model, never()).generate(any(), anyString(), any());
      verify(model, never()).instruct(any(), anyString(), anyString(), anyInt());
    }
  }

  private static Content chunk() {
    return Content.from(dev.langchain4j.data.segment.TextSegment.from("6 modules, 36 lessons"));
  }

  /** A chunk from the knowledge base, with the path its Sources entry is named by. */
  private static Content document(String path) {
    return Content.from(
        dev.langchain4j.data.segment.TextSegment.from(
            "The Kessel Run is a smuggling route.",
            dev.langchain4j.data.document.Metadata.from(net.blantz.rag.RagContract.PATH, path)));
  }

  private static ToolExecution tool(boolean failed) {
    ToolExecution t = mock(ToolExecution.class);
    when(t.hasFailed()).thenReturn(failed);
    return t;
  }

  @Nested
  @DisplayName("provider switch")
  class ProviderSwitch {

    @Test
    @DisplayName("provider=gemini uses GeminiCloudService when enabled")
    void geminiProviderUsesGemini() {
      f.provider("gemini").build();
      when(f.gemini.isEnabled()).thenReturn(true);
      when(f.gemini.generate("hi", "sid")).thenReturn("gemini brainiac answer");
      assertEquals("gemini brainiac answer", generate("sid"));
    }

    @Test
    @DisplayName("provider=gemini falls back to local StrongAgent when disabled")
    void geminiProviderFallsBackWhenDisabled() {
      f.provider("gemini").build();
      when(f.gemini.isEnabled()).thenReturn(false);
      when(f.strongAgent.chat(eq("sid"), eq("hi"), any())).thenReturn(strongResult("local answer"));
      assertEquals("local answer", generate("sid"));
    }

    @Test
    @DisplayName("provider=gemini falls back to local StrongAgent when the call throws")
    void geminiProviderFallsBackOnException() {
      f.provider("gemini").build();
      when(f.gemini.isEnabled()).thenReturn(true);
      when(f.gemini.generate("hi", "sid")).thenThrow(new RuntimeException("gemini down"));
      when(f.strongAgent.chat(eq("sid"), eq("hi"), any()))
          .thenReturn(strongResult("local fallback answer"));
      assertEquals("local fallback answer", generate("sid"));
    }

    @Test
    @DisplayName("provider=anthropic uses AnthropicCloudService when enabled")
    void anthropicProviderUsesAnthropic() {
      f.provider("anthropic").build();
      when(f.anthropic.isEnabled()).thenReturn(true);
      when(f.anthropic.generate("hi", "sid")).thenReturn("anthropic brainiac answer");
      assertEquals("anthropic brainiac answer", generate("sid"));
    }

    @Test
    @DisplayName("provider=anthropic falls back to local StrongAgent when disabled")
    void anthropicProviderFallsBackWhenDisabled() {
      f.provider("anthropic").build();
      when(f.anthropic.isEnabled()).thenReturn(false);
      when(f.strongAgent.chat(eq("sid"), eq("hi"), any())).thenReturn(strongResult("local answer"));
      assertEquals("local answer", generate("sid"));
    }

    @Test
    @DisplayName("provider=local always uses the local StrongAgent + verification pipeline")
    void localProviderUsesLocal() {
      f.provider("local").build();
      when(f.strongAgent.chat(eq("sid"), eq("hi"), any()))
          .thenReturn(strongResult("local only answer"));
      assertAll(
          () -> assertEquals("local only answer", generate("sid")),
          () -> assertTrue(f.strong.streams()));
      noCloudAnswer(f.gemini, f.anthropic);
    }

    @Test
    @DisplayName("unrecognized provider value falls back to the local StrongAgent")
    void unrecognizedProviderFallsBackToLocal() {
      f.groq().provider(" Made-Up-Provider ").build();
      when(f.groqMock.isEnabled()).thenReturn(true);
      when(f.strongAgent.chat(eq("sid"), eq("hi"), any()))
          .thenReturn(strongResult("local via unknown provider"));
      assertAll(
          () -> assertEquals("local via unknown provider", generate("sid")),
          () -> assertEquals("local", f.strong.provider()),
          () -> assertTrue(f.strong.streams()));
      noCloudAnswer(f.groqMock, f.gemini, f.anthropic);
    }

    @Test
    @DisplayName("null provider value defaults to local")
    void nullProviderDefaultsToLocal() {
      f.groq().provider(null).build();
      when(f.groqMock.isEnabled()).thenReturn(true);
      when(f.strongAgent.chat(eq("sid"), eq("hi"), any()))
          .thenReturn(strongResult("local via null default"));
      assertAll(
          () -> assertEquals("local via null default", generate("sid")),
          () -> assertEquals("local", f.strong.provider()));
      noCloudAnswer(f.groqMock, f.gemini, f.anthropic);
    }

    @Test
    @DisplayName("provider can be a chain: the next provider answers when the first fails")
    void providerChain() {
      f.groq().provider(" groq:Some/Model , anthropic ").build();
      when(f.groqMock.isEnabled()).thenReturn(true);
      when(f.anthropic.isEnabled()).thenReturn(true);
      when(f.groqMock.generate(eq("Some/Model"), eq("hi"), eq("sid")))
          .thenThrow(new RuntimeException("groq busy"));
      when(f.anthropic.generate("hi", "sid")).thenReturn("claude answer");
      assertAll(
          () -> assertEquals("claude answer", generate("sid")),
          () -> assertEquals("groq:Some/Model , anthropic", f.strong.provider(), "case kept"),
          () -> assertFalse(f.strong.streams()),
          () -> verifyNoInteractions(f.strongAgent));
    }

    @Test
    @DisplayName("a chain that names an unknown provider anywhere is local")
    void providerChainWithUnknown() {
      for (final String bad : new String[] {"groq,mistral", "mistral:x,groq", "groq,", ":groq"}) {
        final RoutingFixture x = new RoutingFixture().groq().provider(bad);
        x.build();
        assertEquals("local", x.strong.provider(), bad);
      }
      final RoutingFixture ok = new RoutingFixture().provider("openrouter:a/b:free,GEMINI:x");
      ok.build();
      assertEquals("openrouter:a/b:free,GEMINI:x", ok.strong.provider());
    }

    @Test
    @DisplayName("a cloud provider without any chain wired answers locally")
    void providerWithoutChain() {
      f.provider("local").build();
      final StrongAnswerService service =
          new StrongAnswerService(f.strongAgent, null, f.verifier, "groq");
      when(f.strongAgent.chat(eq("sid"), eq("hi"), any())).thenReturn(strongResult("local"));
      assertAll(
          () -> assertEquals("groq", service.provider()),
          () -> assertEquals("local", service.generate(plain("hi", "sid"), "sid", "hi")));
    }

    @Test
    @DisplayName("provider value is trimmed and lower-cased")
    void providerIsNormalized() {
      f.groq().provider(" GROQ ").build();
      when(f.groqMock.isEnabled()).thenReturn(true);
      when(f.groqMock.generate("hi", "sid")).thenReturn("groq answer");
      assertAll(
          () -> assertEquals("groq answer", generate("sid")),
          () -> assertEquals("groq", f.strong.provider()),
          () -> assertFalse(f.strong.streams()));
    }

    @Test
    @DisplayName("provider=groq falls back to local when GroqService is non-null but disabled")
    void groqProviderFallsBackWhenNonNullDisabled() {
      f.groq().build();
      when(f.groqMock.isEnabled()).thenReturn(false);
      when(f.strongAgent.chat(eq("sid"), eq("hi"), any())).thenReturn(strongResult("local answer"));
      assertEquals("local answer", generate("sid"));
    }

    @Test
    @DisplayName("provider=groq falls back to local when no GroqService bean is wired")
    void groqProviderFallsBackWhenNull() {
      f.build();
      when(f.strongAgent.chat(eq("sid"), eq("hi"), any())).thenReturn(strongResult("local answer"));
      assertEquals("local answer", generate("sid"));
    }

    @Test
    @DisplayName("provider=gemini/anthropic fall back to local when the cloud bean is null")
    void cloudProviderFallsBackWhenServiceNull() {
      RoutingFixture gem = new RoutingFixture().noClouds().provider("gemini");
      gem.build();
      when(gem.strongAgent.chat(eq("sid"), eq("hi"), any())).thenReturn(strongResult("g local"));
      RoutingFixture ant = new RoutingFixture().noClouds().provider("anthropic");
      ant.build();
      when(ant.strongAgent.chat(eq("sid"), eq("hi"), any())).thenReturn(strongResult("a local"));
      assertAll(
          () -> assertEquals("g local", gem.strong.generate(plain("hi", "sid"), "sid", "hi")),
          () -> assertEquals("a local", ant.strong.generate(plain("hi", "sid"), "sid", "hi")));
    }

    @Test
    @DisplayName("Groq enabled — generate() called directly, no strongAgent or verify pass")
    void groqGeneratesBypassesLocal() {
      f.groq().verifyStrong().build();
      when(f.groqMock.isEnabled()).thenReturn(true);
      when(f.groqMock.generate("hi", "g1")).thenReturn("Entropy is disorder.");
      assertEquals("Entropy is disorder.", generate("g1"));
      verifyNoInteractions(f.strongAgent, f.critic1Agent);
    }

    @Test
    @DisplayName("Groq exception falls back to local StrongAgent, Groq still verifies")
    void groqExceptionFallsBackToLocal() {
      f.groq().verifyStrong().build();
      when(f.groqMock.isEnabled()).thenReturn(true);
      when(f.groqMock.generate("hi", "g3")).thenThrow(new RuntimeException("rate limit"));
      when(f.strongAgent.chat(eq("g3"), eq("hi"), any()))
          .thenReturn(strongResult("Entropy is disorder."));
      f.groqVerdict("VERIFIED");

      assertAll(
          () -> assertEquals("Entropy is disorder.", generate("g3")),
          () -> verify(f.strongAgent).chat(eq("g3"), eq("hi"), any()),
          () ->
              verify(f.groqMock)
                  .instruct(
                      eq("groq-model"), eq(CloudPrompts.VERIFY_SYSTEM), anyString(), anyInt()),
          () -> verifyNoInteractions(f.critic1Agent));
    }

    @Test
    @DisplayName("the local agent searches with the decision's search text")
    void searchParamsFromDecision() {
      f.provider("local").build();
      RouteDecision d =
          new RouteDecision(
              "hi",
              "sid",
              null,
              null,
              "prev\nhi",
              "prev\nanswer\nhi",
              null,
              null,
              null,
              false,
              null,
              null,
              false);
      when(f.strongAgent.chat(eq("sid"), eq("hi"), any())).thenReturn(strongResult("x"));
      f.strong.generate(d, "sid", "hi");
      verify(f.strongAgent)
          .chat(eq("sid"), eq("hi"), argThat(p -> "prev\nanswer\nhi".equals(p.get("searchText"))));
    }
  }

  @Nested
  @DisplayName("which cloud provider a flagged answer is escalated to")
  class EscalationTargets {

    /** What a cloud provider is like when the answer is flagged. */
    private static final int ABSENT = 0;

    private static final int DISABLED = 1;
    private static final int BLOCKED = 2;
    private static final int AVAILABLE = 3;

    private String answerFlaggedBy(final String provider, final int state) {
      final RoutingFixture fx = new RoutingFixture().provider("local").verifyStrong();
      fx.escalateTo(provider);
      if (state == ABSENT && !"groq".equals(provider)) fx.noClouds();
      if (!"groq".equals(provider) || state != ABSENT) fx.groq();
      fx.build();
      final boolean enabled = state >= BLOCKED;
      final boolean blocked = state == BLOCKED;
      switch (provider) {
        case "anthropic" -> {
          lenient().when(fx.anthropic.isEnabled()).thenReturn(enabled);
          lenient().when(fx.anthropic.isBlocked()).thenReturn(blocked);
          lenient().when(fx.anthropic.generate("hi")).thenReturn("from claude");
        }
        case "gemini" -> {
          lenient().when(fx.gemini.isEnabled()).thenReturn(enabled);
          lenient().when(fx.gemini.isBlocked()).thenReturn(blocked);
          lenient().when(fx.gemini.generate("hi")).thenReturn("from gemini");
        }
        default -> {
          lenient().when(fx.groqMock.isEnabled()).thenReturn(enabled);
          lenient().when(fx.groqMock.isBlocked()).thenReturn(blocked);
          lenient().when(fx.groqMock.generate("hi")).thenReturn("from groq");
        }
      }
      lenient()
          .when(fx.strongAgent.chat(eq("s"), eq("hi"), any()))
          .thenReturn(strongResult("local"));
      lenient().when(fx.critic1Agent.verify(anyString(), anyString())).thenReturn("wrong date");
      lenient().when(fx.critic1Agent.correct(anyString(), anyString())).thenReturn("corrected");
      fx.groqVerdict("wrong date");
      lenient()
          .when(
              fx.groqMock.instruct(
                  eq("groq-model"), eq(CloudPrompts.CORRECT_SYSTEM), anyString(), anyInt()))
          .thenReturn("corrected");
      return fx.strong.generate(plain("hi", "s"), "s", "hi");
    }

    @ParameterizedTest
    @ValueSource(strings = {"anthropic", "gemini", "groq"})
    @DisplayName("a flagged answer is escalated only to a provider that exists, is on and is open")
    void escalatesOnlyToAProviderThatCanTakeIt(final String provider) {
      final String expected = "from " + ("anthropic".equals(provider) ? "claude" : provider);
      assertAll(
          () -> assertEquals("corrected", answerFlaggedBy(provider, ABSENT), "absent"),
          () -> assertEquals("corrected", answerFlaggedBy(provider, DISABLED), "disabled"),
          () -> assertEquals("corrected", answerFlaggedBy(provider, BLOCKED), "blocked"),
          () -> assertEquals(expected, answerFlaggedBy(provider, AVAILABLE), "available"));
    }
  }

  @Nested
  @DisplayName("grounding")
  class Grounding {

    private Result<String> result(String text, List<Content> sources, List<ToolExecution> tools) {
      return Result.<String>builder().content(text).sources(sources).toolExecutions(tools).build();
    }

    @Test
    @DisplayName("an answer grounded in retrieved chunks skips verification")
    void groundedInChunksSkipsVerification() {
      f.provider("local").verifyStrong().build();
      when(f.strongAgent.chat(eq("g"), eq("hi"), any()))
          .thenReturn(result("grounded", List.of(chunk()), List.of()));
      assertEquals("grounded", generate("g"));
      verifyNoInteractions(f.critic1Agent);
    }

    @Test
    @DisplayName("an answer from knowledge-base documents names them, as a RAG answer does")
    void namesItsDocuments() {
      f.provider("local").verifyStrong().build();
      when(f.strongAgent.chat(eq("g"), eq("hi"), any()))
          .thenReturn(result("Han Solo.", List.of(document("wookieepedia/Kessel_Run.html")), null));
      assertEquals("Han Solo.\n\n**Sources:** Kessel_Run", generate("g"));
    }

    @Test
    @DisplayName("a verified answer names its documents too")
    void verifiedNamesItsDocuments() {
      f.provider("local").build();
      when(f.strongAgent.chat(eq("g"), eq("hi"), any()))
          .thenReturn(result("Han Solo.", List.of(document("a/Kessel_Run.html")), null));
      assertEquals("Han Solo.\n\n**Sources:** Kessel_Run", generate("g"));
    }

    @Test
    @DisplayName("an answer built on a successful tool call skips verification")
    void groundedInToolSkipsVerification() {
      f.provider("local").verifyStrong().build();
      // One failed call among the successful ones does not undo the grounding.
      final List<ToolExecution> mixed = List.of(tool(true), tool(false));
      when(f.strongAgent.chat(eq("g"), eq("hi"), any()))
          .thenReturn(result("from the page", null, mixed));
      assertEquals("from the page", generate("g"));
      verifyNoInteractions(f.critic1Agent);
    }

    @Test
    @DisplayName("only failed tool calls (or none reported) still get verified")
    void failedToolsStillVerified() {
      f.provider("local").verifyStrong().build();
      ToolExecution failed = tool(true);
      when(f.strongAgent.chat(eq("g"), eq("hi"), any()))
          .thenReturn(result("guess", List.of(), List.of(failed)));
      when(f.strongAgent.chat(eq("h"), eq("hi"), any())).thenReturn(result("guess", null, null));
      when(f.critic1Agent.verify(anyString(), anyString())).thenReturn("VERIFIED");

      assertEquals("guess", generate("g"));
      assertEquals("guess", generate("h"));
      verify(f.critic1Agent).verify(startsWith("g:verify:"), anyString());
      verify(f.critic1Agent).verify(startsWith("h:verify:"), anyString());
    }

    @Test
    @DisplayName("with verification off a grounded answer still passes through the verifier")
    void verificationOffStillPassesThroughTheVerifier() {
      final AnswerVerifier off = mock(AnswerVerifier.class);
      when(off.isEnabled()).thenReturn(false);
      when(off.apply(anyString(), anyString(), anyString(), any())).thenReturn("passed on");
      f.provider("local").build();
      final StrongAnswerService service =
          new StrongAnswerService(f.strongAgent, null, off, "local");
      when(f.strongAgent.chat(eq("g"), eq("hi"), any()))
          .thenReturn(result("grounded", List.of(chunk()), List.of()));
      assertEquals("passed on", service.generate(plain("hi", "g"), "g", "hi"));
    }

    @Test
    @DisplayName("the skipped verification is logged only for a grounded answer, with its counts")
    void groundingIsLogged() {
      f.provider("local").verifyStrong().build();
      final ToolExecution ok = tool(false);
      final ToolExecution failed = tool(true);
      when(f.strongAgent.chat(eq("g"), eq("hi"), any()))
          .thenReturn(result("grounded", List.of(chunk()), List.of(ok, failed)));
      when(f.strongAgent.chat(eq("u"), eq("hi"), any())).thenReturn(strongResult("guess"));
      when(f.critic1Agent.verify(startsWith("u:verify:"), anyString())).thenReturn("VERIFIED");
      try (LogCapture log = new LogCapture(StrongAnswerService.class)) {
        generate("u");
        assertTrue(log.lines().stream().noneMatch(l -> l.contains("skipped")), "ungrounded");
        generate("g");
        assertEquals(
            List.of(
                "Verification: skipped — answer grounded in 1 chunk(s) and 1 tool result(s)"
                    + " session=g"),
            log.lines().stream().filter(l -> l.contains("skipped")).toList());
      }
    }

    @Test
    @DisplayName("with verification off a grounded answer is not reported as grounded")
    void verificationOff() {
      f.provider("local").build();
      when(f.strongAgent.chat(eq("g"), eq("hi"), any()))
          .thenReturn(result("grounded", List.of(chunk()), List.of()));
      assertEquals("grounded", generate("g"));
      verifyNoInteractions(f.critic1Agent);
    }
  }

  @Nested
  @DisplayName("stream")
  class Stream {

    private void stream(String sid) {
      f.strong.stream(plain("q", sid), sid, "q", pieces::add);
    }

    @Test
    @DisplayName("local brainiac streams each piece; a grounded answer gets no verification")
    void streamsGroundedAnswer() {
      f.provider("local").verifyStrong().build();
      when(f.strongAgent.chatStream(eq("st"), eq("q"), any()))
          .thenReturn(TestTokenStream.grounded(List.of(chunk()), List.of(), "Six ", "modules."));
      stream("st");
      assertEquals(List.of("Six ", "modules."), pieces);
      verifyNoInteractions(f.critic1Agent);
    }

    @Test
    @DisplayName("a streamed answer from documents ends with their Sources line")
    void streamedNamesItsDocuments() {
      f.provider("local").verifyStrong().build();
      when(f.strongAgent.chatStream(eq("st"), eq("q"), any()))
          .thenReturn(
              TestTokenStream.grounded(
                  List.of(document("wookieepedia/Kessel_Run.html")), List.of(), "Han Solo."));
      stream("st");
      assertEquals(List.of("Han Solo.", "\n\n**Sources:** Kessel_Run"), pieces);
    }

    @Test
    @DisplayName("an ungrounded streamed answer gets flagged claims appended as a note")
    void streamedFlagsAppended() {
      f.provider("local").verifyStrong().build();
      ToolExecution failed = tool(true);
      when(f.strongAgent.chatStream(eq("st"), eq("q"), any()))
          .thenReturn(TestTokenStream.grounded(List.of(), List.of(failed), "Answer."));
      when(f.critic1Agent.verify(startsWith("st:verify:"), contains("Answer.")))
          .thenReturn("Date is wrong.");

      stream("st");

      assertAll(
          () -> assertEquals("Answer.", pieces.get(0)),
          () -> assertTrue(pieces.get(1).contains("Verification notes:** Date is wrong.")),
          () -> verify(f.critic1Agent, never()).correct(anyString(), anyString()));
    }

    @Test
    @DisplayName("a verified, failed or disabled check adds no note to a streamed answer")
    void streamedNoNote() {
      f.provider("local").verifyStrong().build();
      when(f.strongAgent.chatStream(anyString(), eq("q"), any()))
          .thenAnswer(inv -> TestTokenStream.of("Answer."));
      when(f.critic1Agent.verify(startsWith("a:verify:"), anyString())).thenReturn("VERIFIED");
      when(f.critic1Agent.verify(startsWith("b:verify:"), anyString()))
          .thenThrow(new RuntimeException("x"));
      stream("a");
      stream("b");
      RoutingFixture off = new RoutingFixture().provider("local");
      off.build();
      when(off.strongAgent.chatStream(anyString(), eq("q"), any()))
          .thenReturn(TestTokenStream.of("Answer."));
      off.strong.stream(plain("q", "c"), "c", "q", pieces::add);

      assertEquals(List.of("Answer.", "Answer.", "Answer."), pieces);
    }

    @Test
    @DisplayName("Groq verifies streamed answers when it is enabled")
    void streamedGroqVerifier() {
      f.groq().provider("local").verifyStrong().build();
      when(f.groqMock.isEnabled()).thenReturn(true);
      f.groqVerdict("Check the year.");
      when(f.strongAgent.chatStream(eq("gq"), eq("q"), any())).thenReturn(TestTokenStream.of("A."));
      stream("gq");
      assertTrue(pieces.get(1).contains("Check the year."));
    }

    @Test
    @DisplayName("a streamed brainiac failure surfaces as IllegalStateException")
    void streamedFailure() {
      f.provider("local").build();
      when(f.strongAgent.chatStream(eq("f"), eq("q"), any()))
          .thenReturn(TestTokenStream.failing(new RuntimeException("ollama down")));
      IllegalStateException e = assertThrows(IllegalStateException.class, () -> stream("f"));
      assertTrue(e.getMessage().contains("brainiac answer failed"));
    }
  }

  @Nested
  @DisplayName("escalation to a cloud model")
  class Escalation {

    private void flagged(String sid) {
      when(f.strongAgent.chat(eq(sid), eq("hi"), any())).thenReturn(strongResult("local"));
      when(f.critic1Agent.verify(startsWith(sid + ":verify:"), anyString())).thenReturn("Wrong.");
    }

    @Test
    @DisplayName("a flagged local answer is replaced by Claude's; no correction runs")
    void anthropic() {
      f.provider("local").verifyStrong().escalateTo("anthropic").build();
      flagged("e");
      when(f.anthropic.isEnabled()).thenReturn(true);
      when(f.anthropic.generate("hi")).thenReturn("claude answer");
      assertEquals("claude answer", generate("e"));
      verify(f.critic1Agent, never()).correct(anyString(), anyString());
    }

    @Test
    @DisplayName("Gemini and Groq can be the escalation target too")
    void geminiAndGroq() {
      f.groq().provider("local").verifyStrong().escalateTo("gemini").build();
      when(f.strongAgent.chat(anyString(), eq("hi"), any())).thenReturn(strongResult("local"));
      f.groqVerdict("Wrong.");
      when(f.groqMock.isEnabled()).thenReturn(true);
      when(f.gemini.isEnabled()).thenReturn(true);
      when(f.gemini.generate("hi")).thenReturn("gemini answer");
      assertEquals("gemini answer", generate("e"));

      RoutingFixture g =
          new RoutingFixture().groq().provider("local").verifyStrong().escalateTo("GROQ");
      g.build();
      when(g.strongAgent.chat(anyString(), eq("hi"), any())).thenReturn(strongResult("local"));
      when(g.groqMock.isEnabled()).thenReturn(true);
      g.groqVerdict("Wrong.");
      when(g.groqMock.generate("hi")).thenReturn("groq answer");
      assertEquals("groq answer", g.strong.generate(plain("hi", "e"), "e", "hi"));
    }

    @Test
    @DisplayName("no key, a blocked gate, none or an unknown target: the correction pass runs")
    void notEscalated() {
      for (String to : new String[] {"anthropic", "gemini", "groq", "none", "other"}) {
        RoutingFixture x = new RoutingFixture().provider("local").verifyStrong().escalateTo(to);
        x.build();
        when(x.strongAgent.chat(anyString(), eq("hi"), any())).thenReturn(strongResult("local"));
        when(x.critic1Agent.verify(anyString(), anyString())).thenReturn("Wrong.");
        when(x.critic1Agent.correct(anyString(), anyString())).thenReturn("fixed");
        assertEquals("fixed", x.strong.generate(plain("hi", "n"), "n", "hi"), to);
      }
      RoutingFixture blocked =
          new RoutingFixture().provider("local").verifyStrong().escalateTo("anthropic");
      blocked.build();
      when(blocked.strongAgent.chat(anyString(), eq("hi"), any())).thenReturn(strongResult("l"));
      when(blocked.critic1Agent.verify(anyString(), anyString())).thenReturn("Wrong.");
      when(blocked.critic1Agent.correct(anyString(), anyString())).thenReturn("fixed");
      lenient().when(blocked.anthropic.isEnabled()).thenReturn(true);
      when(blocked.anthropic.isBlocked()).thenReturn(true);
      assertEquals("fixed", blocked.strong.generate(plain("hi", "b"), "b", "hi"));
      verify(blocked.anthropic, never()).generate(anyString());

      RoutingFixture gemBlocked =
          new RoutingFixture().groq().provider("local").verifyStrong().escalateTo("gemini");
      gemBlocked.build();
      when(gemBlocked.strongAgent.chat(anyString(), eq("hi"), any())).thenReturn(strongResult("l"));
      when(gemBlocked.critic1Agent.verify(anyString(), anyString())).thenReturn("Wrong.");
      when(gemBlocked.critic1Agent.correct(anyString(), anyString())).thenReturn("fixed");
      lenient().when(gemBlocked.gemini.isEnabled()).thenReturn(true);
      when(gemBlocked.gemini.isBlocked()).thenReturn(true);
      assertEquals("fixed", gemBlocked.strong.generate(plain("hi", "b"), "b", "hi"));

      RoutingFixture groqBlocked =
          new RoutingFixture().groq().provider("local").verifyStrong().escalateTo("groq");
      groqBlocked.build();
      when(groqBlocked.strongAgent.chat(anyString(), eq("hi"), any()))
          .thenReturn(strongResult("l"));
      lenient().when(groqBlocked.groqMock.isEnabled()).thenReturn(true);
      when(groqBlocked.groqMock.isBlocked()).thenReturn(true);
      when(groqBlocked.critic1Agent.verify(anyString(), anyString())).thenReturn("Wrong.");
      when(groqBlocked.critic1Agent.correct(anyString(), anyString())).thenReturn("fixed");
      assertEquals("fixed", groqBlocked.strong.generate(plain("hi", "b"), "b", "hi"));

      RoutingFixture missing = new RoutingFixture().noClouds().provider("local").verifyStrong();
      missing.escalateTo("anthropic").build();
      when(missing.strongAgent.chat(anyString(), eq("hi"), any())).thenReturn(strongResult("l"));
      when(missing.critic1Agent.verify(anyString(), anyString())).thenReturn("Wrong.");
      when(missing.critic1Agent.correct(anyString(), anyString())).thenReturn("fixed");
      assertEquals("fixed", missing.strong.generate(plain("hi", "m"), "m", "hi"));
      for (String to : new String[] {"gemini", "groq"}) {
        RoutingFixture none = new RoutingFixture().noClouds().provider("local").verifyStrong();
        none.escalateTo(to).build();
        when(none.strongAgent.chat(anyString(), eq("hi"), any())).thenReturn(strongResult("l"));
        when(none.critic1Agent.verify(anyString(), anyString())).thenReturn("Wrong.");
        when(none.critic1Agent.correct(anyString(), anyString())).thenReturn("fixed");
        assertEquals("fixed", none.strong.generate(plain("hi", "m"), "m", "hi"));
      }
      assertNotNull(new StrongAnswerService(null, null, null, "local").provider());
    }

    @Test
    @DisplayName("a streamed flagged answer gets the note, then a second opinion")
    void streamed() {
      f.provider("local").verifyStrong().escalateTo("anthropic").build();
      when(f.strongAgent.chatStream(anyString(), eq("q"), any()))
          .thenAnswer(inv -> TestTokenStream.of("Answer."));
      when(f.critic1Agent.verify(anyString(), anyString())).thenReturn("Date is wrong.");
      when(f.anthropic.isEnabled()).thenReturn(true);
      when(f.anthropic.generate("q"))
          .thenReturn("Claude says 1969.", " ")
          .thenThrow(new IllegalStateException("down"));
      f.strong.stream(plain("q", "s"), "s", "q", pieces::add);
      assertEquals(3, pieces.size());
      assertTrue(pieces.get(2).contains("**Second opinion from Claude**"));
      assertTrue(pieces.get(2).endsWith("Claude says 1969."));
      pieces.clear();
      f.strong.stream(plain("q", "s"), "s", "q", pieces::add);
      f.strong.stream(plain("q", "s"), "s", "q", pieces::add);
      assertEquals(4, pieces.size(), "a blank or failed second opinion adds nothing");

      // The gate shutting between the check and the call is a failure, and is said.
      doThrow(new net.blantz.airouter.cloud.CloudBlockedException("budget spent"))
          .when(f.anthropic)
          .generate("q");
      try (LogCapture log = new LogCapture(StrongAnswerService.class)) {
        pieces.clear();
        f.strong.stream(plain("q", "s"), "s", "q", pieces::add);
        assertEquals(2, pieces.size());
        assertTrue(
            log.lines().stream()
                .anyMatch(
                    l ->
                        l.startsWith("Escalation: failed session=s") && l.contains("budget spent")),
            log.lines().toString());
      }

      // A second opinion that answers nothing is not a failed one.
      doReturn(null).when(f.anthropic).generate("q");
      try (LogCapture log = new LogCapture(StrongAnswerService.class)) {
        pieces.clear();
        f.strong.stream(plain("q", "s"), "s", "q", pieces::add);
        assertEquals(2, pieces.size());
        assertTrue(log.lines().stream().noneMatch(l -> l.contains("Escalation:")), "no failure");
      }

      RoutingFixture none = new RoutingFixture().provider("local").verifyStrong();
      none.build();
      when(none.strongAgent.chatStream(anyString(), eq("q"), any()))
          .thenReturn(TestTokenStream.of("Answer."));
      when(none.critic1Agent.verify(anyString(), anyString())).thenReturn("Date is wrong.");
      final List<String> out = new ArrayList<>();
      none.strong.stream(plain("q", "s"), "s", "q", out::add);
      assertEquals(2, out.size());
    }

    @Test
    @DisplayName("a brainiac provider refused by the cloud gate falls back to the local answer")
    void brainiacBlocked() {
      f.provider("anthropic").build();
      when(f.anthropic.isEnabled()).thenReturn(true);
      when(f.anthropic.generate("hi", "sid"))
          .thenThrow(new net.blantz.airouter.cloud.CloudBlockedException("off"));
      when(f.strongAgent.chat(eq("sid"), eq("hi"), any())).thenReturn(strongResult("local"));
      assertEquals("local", generate("sid"));
    }
  }
}
