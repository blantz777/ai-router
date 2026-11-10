package com.lantz.airouter.service;

import static com.lantz.airouter.service.RoutingFixture.plain;
import static com.lantz.airouter.service.RoutingFixture.strongResult;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.lantz.airouter.TestTokenStream;
import dev.langchain4j.rag.content.Content;
import dev.langchain4j.service.Result;
import dev.langchain4j.service.tool.ToolExecution;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
@DisplayName("StrongAnswerService")
class StrongAnswerServiceTest {

  private final RoutingFixture f = new RoutingFixture();
  private final List<String> pieces = new ArrayList<>();

  private String generate(String sid) {
    return f.strong.generate(plain("hi", sid), sid, "hi");
  }

  private static Content chunk() {
    return Content.from(dev.langchain4j.data.segment.TextSegment.from("6 modules, 36 lessons"));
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
      verifyNoInteractions(f.gemini, f.anthropic);
    }

    @Test
    @DisplayName("unrecognized provider value falls back to Groq behaviour (default case)")
    void unrecognizedProviderFallsBackToGroq() {
      f.groq().provider("Made-Up-Provider").build();
      when(f.groqMock.isEnabled()).thenReturn(true);
      when(f.groqMock.generate("hi", "sid")).thenReturn("groq via default case");
      assertAll(
          () -> assertEquals("groq via default case", generate("sid")),
          () -> assertEquals("made-up-provider", f.strong.provider()),
          () -> assertFalse(f.strong.streams()));
    }

    @Test
    @DisplayName("null provider value defaults to groq")
    void nullProviderDefaultsToGroq() {
      f.groq().provider(null).build();
      when(f.groqMock.isEnabled()).thenReturn(true);
      when(f.groqMock.generate("hi", "sid")).thenReturn("groq via null default");
      assertAll(
          () -> assertEquals("groq via null default", generate("sid")),
          () -> assertEquals("groq", f.strong.provider()));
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
      when(f.groqMock.verify(anyString())).thenReturn("VERIFIED");

      assertAll(
          () -> assertEquals("Entropy is disorder.", generate("g3")),
          () -> verify(f.strongAgent).chat(eq("g3"), eq("hi"), any()),
          () -> verify(f.groqMock).verify(anyString()),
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
    @DisplayName("an answer built on a successful tool call skips verification")
    void groundedInToolSkipsVerification() {
      f.provider("local").verifyStrong().build();
      ToolExecution ok = tool(false);
      when(f.strongAgent.chat(eq("g"), eq("hi"), any()))
          .thenReturn(result("from the page", null, List.of(ok)));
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
      when(f.groqMock.verify(anyString())).thenReturn("Check the year.");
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
}
