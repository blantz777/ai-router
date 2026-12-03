package com.lantz.airouter.service;

import static com.lantz.airouter.service.RoutingFixture.plain;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.lantz.airouter.agents.StrongAgent;
import dev.langchain4j.rag.content.Content;
import dev.langchain4j.service.Result;
import dev.langchain4j.service.tool.ToolExecution;
import java.util.List;
import java.util.function.Function;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/** Escalation target selection and the grounded check of {@link StrongAnswerService}. */
@DisplayName("StrongAnswerService (escalation and grounding)")
class StrongAnswerServiceMutationTest {

  private final StrongAgent agent = mock(StrongAgent.class);
  private final AnswerVerifier verifier = mock(AnswerVerifier.class);
  private final GroqService groq = mock(GroqService.class);
  private final GeminiCloudService gemini = mock(GeminiCloudService.class);
  private final AnthropicCloudService anthropic = mock(AnthropicCloudService.class);

  private static Result<String> result(
      final String text, final List<Content> sources, final List<ToolExecution> tools) {
    return Result.<String>builder().content(text).sources(sources).toolExecutions(tools).build();
  }

  private static ToolExecution tool(final boolean failed) {
    final ToolExecution t = mock(ToolExecution.class);
    when(t.hasFailed()).thenReturn(failed);
    return t;
  }

  /** The escalation function the verifier gets, for a local answer that isn't grounded. */
  @SuppressWarnings("unchecked")
  private Function<String, String> escalationFor(final StrongAnswerService service) {
    when(agent.chat(eq("s"), eq("q"), any())).thenReturn(result("local", List.of(), List.of()));
    final ArgumentCaptor<Function<String, String>> escalate =
        ArgumentCaptor.forClass(Function.class);
    when(verifier.apply(eq("s"), eq("q"), eq("local"), escalate.capture())).thenReturn("checked");
    assertEquals("checked", service.generate(plain("q", "s"), "s", "q"));
    return escalate.getValue();
  }

  private StrongAnswerService local(final String escalateTo) {
    return new StrongAnswerService(agent, groq, gemini, anthropic, verifier, "local", escalateTo);
  }

  @Test
  @DisplayName("anthropic: escalates only when the bean exists, is enabled and not blocked")
  void anthropicTarget() {
    assertNull(
        escalationFor(
            new StrongAnswerService(agent, groq, gemini, null, verifier, "local", "anthropic")));
    assertNull(escalationFor(local("anthropic")));
    when(anthropic.isEnabled()).thenReturn(true);
    when(anthropic.isBlocked()).thenReturn(true);
    assertNull(escalationFor(local("anthropic")));
    when(anthropic.isBlocked()).thenReturn(false);
    when(anthropic.generate("q")).thenReturn("claude");
    final Function<String, String> escalate = escalationFor(local("anthropic"));
    assertNotNull(escalate);
    assertEquals("claude", escalate.apply("flagged"));
  }

  @Test
  @DisplayName("gemini: escalates only when the bean exists, is enabled and not blocked")
  void geminiTarget() {
    assertNull(
        escalationFor(
            new StrongAnswerService(agent, groq, null, anthropic, verifier, "local", "gemini")));
    assertNull(escalationFor(local("gemini")));
    when(gemini.isEnabled()).thenReturn(true);
    when(gemini.isBlocked()).thenReturn(true);
    assertNull(escalationFor(local("gemini")));
    when(gemini.isBlocked()).thenReturn(false);
    when(gemini.generate("q")).thenReturn("gem");
    assertEquals("gem", escalationFor(local("gemini")).apply("flagged"));
  }

  @Test
  @DisplayName("groq: escalates only when the bean exists, is enabled and not blocked")
  void groqTarget() {
    assertNull(
        escalationFor(
            new StrongAnswerService(agent, null, gemini, anthropic, verifier, "local", "groq")));
    assertNull(escalationFor(local("groq")));
    when(groq.isEnabled()).thenReturn(true);
    when(groq.isBlocked()).thenReturn(true);
    assertNull(escalationFor(local("groq")));
    when(groq.isBlocked()).thenReturn(false);
    when(groq.generate("q")).thenReturn("fast cloud");
    assertEquals("fast cloud", escalationFor(local("groq")).apply("flagged"));
  }

  @Test
  @DisplayName("grounded only with verification on and a chunk or a successful tool")
  void grounded() {
    final StrongAnswerService service = local("none");
    when(verifier.apply(anyString(), anyString(), anyString(), any())).thenReturn("verified");

    // Verification on, a chunk: grounded, no verification.
    when(verifier.isEnabled()).thenReturn(true);
    when(agent.chat(eq("a"), eq("q"), any()))
        .thenReturn(result("chunked", List.of(Content.from("a chunk")), List.of()));
    assertEquals("chunked", service.generate(plain("q", "a"), "a", "q"));
    verify(verifier, never()).apply(eq("a"), anyString(), anyString(), any());

    // A successful tool grounds it as well.
    final List<ToolExecution> mixed = List.of(tool(true), tool(false));
    when(agent.chat(eq("b"), eq("q"), any())).thenReturn(result("tooled", List.of(), mixed));
    assertEquals("tooled", service.generate(plain("q", "b"), "b", "q"));

    // Only failed tools: verified.
    final List<ToolExecution> failed = List.of(tool(true));
    when(agent.chat(eq("c"), eq("q"), any())).thenReturn(result("failed tools", List.of(), failed));
    assertEquals("verified", service.generate(plain("q", "c"), "c", "q"));

    // No sources or tools reported at all: verified.
    when(agent.chat(eq("d"), eq("q"), any())).thenReturn(result("bare", null, null));
    assertEquals("verified", service.generate(plain("q", "d"), "d", "q"));

    // Verification off: a chunk doesn't skip apply (which returns the answer as is).
    when(verifier.isEnabled()).thenReturn(false);
    when(agent.chat(eq("e"), eq("q"), any()))
        .thenReturn(result("off", List.of(Content.from("a chunk")), List.of()));
    assertEquals("verified", service.generate(plain("q", "e"), "e", "q"));
  }
}
