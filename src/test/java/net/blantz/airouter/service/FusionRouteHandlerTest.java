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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import net.blantz.airouter.TestTokenStream;
import net.blantz.airouter.agents.FusionJudge;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

@DisplayName("FusionRouteHandler")
class FusionRouteHandlerTest {

  private static final String SID = "s1";
  private static final String PROMPT = "Why is the sky blue?";

  private final FusionProperties props = new FusionProperties();
  private final FusionPanel panel = mock(FusionPanel.class);
  private final FusionJudge judge = mock(FusionJudge.class);
  private final StrongAnswerService strong = mock(StrongAnswerService.class);
  private final ConversationMemoryService memory = mock(ConversationMemoryService.class);
  private final RouteDecision decision = RoutingFixture.plain(PROMPT, SID);
  private FusionRouteHandler handler;

  @BeforeEach
  void setUp() {
    props.setEnabled(true);
    handler = new FusionRouteHandler(props, panel, judge, strong, memory);
    when(judge.merge(anyString())).thenReturn(TestTokenStream.of("Rayleigh ", "scattering."));
  }

  private static FusionPanel.Member member(final String name, final String answer) {
    return new FusionPanel.Member(name, prompt -> answer);
  }

  private String streamed() {
    final List<String> pieces = new ArrayList<>();
    handler.stream(decision, SID, PROMPT, pieces::add);
    return String.join("", pieces);
  }

  @Test
  @DisplayName("is the fusion role, streams, and names itself for the dispatch log")
  void identity() {
    assertEquals(Role.FUSION, handler.role());
    assertEquals("fusion", handler.role().key());
    assertTrue(handler.streams());
    assertEquals("Fusion (panel + judge)", handler.label());
  }

  @Test
  @DisplayName("refuses when the alias is off, asking nobody")
  void off() {
    props.setEnabled(false);
    final IllegalStateException e =
        assertThrows(IllegalStateException.class, () -> handler.answer(decision, SID, PROMPT));
    assertTrue(e.getMessage().contains("cluster.fusion.enabled=true"), e.getMessage());
    assertThrows(
        IllegalStateException.class, () -> handler.stream(decision, SID, PROMPT, text -> {}));
    verify(panel, never()).members();
    verify(panel, never()).held();
  }

  @Test
  @DisplayName("gives the judge the question and every answer, and returns its answer with a note")
  void merges() {
    when(panel.members())
        .thenReturn(
            List.of(member("brainiac (big)", " Scattering. "), member("plan (mid)", "Ozone.")));
    final String answer = handler.answer(decision, SID, PROMPT);
    assertEquals(
        "Rayleigh scattering.\n\n---\n*Fusion: 2 of 2 answered (brainiac (big), plan (mid));"
            + " one answer written from theirs by brainiac.*",
        answer);
    final ArgumentCaptor<String> asked = ArgumentCaptor.forClass(String.class);
    verify(judge).merge(asked.capture());
    assertEquals(
        "Question:\n" + PROMPT + "\n\n=== Answer 1 ===\nScattering.\n\n=== Answer 2 ===\nOzone.",
        asked.getValue());
    verify(memory).recordToMemory(PROMPT, answer, SID);
    verify(strong, never()).generate(any(), anyString(), anyString());
  }

  @Test
  @DisplayName("streams a line per member before the judge's answer")
  void progress() {
    when(panel.members())
        .thenReturn(List.of(member("brainiac (big)", "A"), member("plan (mid)", "B")));
    final String text = streamed();
    assertTrue(
        text.startsWith("> Asking brainiac (big), plan (mid)…\n> brainiac (big) answered ("), text);
    assertTrue(text.contains(" s)\n> plan (mid) answered ("), text);
    assertTrue(text.contains(" s)\n\nRayleigh scattering.\n\n---\n*Fusion: 2 of 2 answered"), text);
    final ArgumentCaptor<String> kept = ArgumentCaptor.forClass(String.class);
    verify(memory)
        .recordToMemory(
            org.mockito.ArgumentMatchers.eq(PROMPT),
            kept.capture(),
            org.mockito.ArgumentMatchers.eq(SID));
    assertTrue(kept.getValue().startsWith("Rayleigh scattering."), kept.getValue());
  }

  @Test
  @DisplayName("leaves out a member that fails, answers nothing or is too slow, and says which")
  void leavesOut() {
    props.setMemberTimeout(Duration.ofMillis(300));
    final FusionPanel.Member failing =
        new FusionPanel.Member(
            "bad",
            prompt -> {
              throw new IOException("HTTP 503");
            });
    final FusionPanel.Member slow =
        new FusionPanel.Member(
            "slow",
            prompt -> {
              Thread.sleep(5_000);
              return "late";
            });
    when(panel.members())
        .thenReturn(
            List.of(member("a", "A"), failing, member("blank", "  "), slow, member("b", "B")));
    final String text = streamed();
    assertTrue(text.contains("> bad left out: failed\n"), text);
    assertTrue(text.contains("> blank left out: answered nothing\n"), text);
    assertTrue(text.contains("> slow left out: too slow\n"), text);
    assertTrue(text.contains("*Fusion: 2 of 5 answered (a, b);"), text);
    final ArgumentCaptor<String> asked = ArgumentCaptor.forClass(String.class);
    verify(judge).merge(asked.capture());
    assertFalse(asked.getValue().contains("late"), asked.getValue());
    assertTrue(asked.getValue().endsWith("=== Answer 2 ===\nB"), asked.getValue());
  }

  @Test
  @DisplayName("with fewer than two answers gives the brainiac answer alone and says so")
  void tooFew() {
    when(panel.members()).thenReturn(List.of(member("a", "A"), member("blank", "")));
    when(strong.generate(decision, SID, PROMPT)).thenReturn("Plain.");
    assertEquals(
        "> Only 1 of 2 panel members answered, so this is the brainiac answer alone.\n\nPlain.",
        handler.answer(decision, SID, PROMPT));
    verify(judge, never()).merge(anyString());
    verify(memory, never()).recordToMemory(anyString(), anyString(), anyString());
  }

  @Test
  @DisplayName("streams the brainiac answer when it streams, and otherwise sends it whole")
  void fallbackStreams() {
    when(panel.members()).thenReturn(List.of());
    when(strong.streams()).thenReturn(true);
    doAnswer(
        call -> {
          final Consumer<String> onText = call.getArgument(3);
          onText.accept("Str");
          onText.accept("eamed.");
          return null;
        })
        .when(strong)
        .stream(any(), anyString(), anyString(), any());
    assertTrue(
        streamed()
            .endsWith("members answered, so this is the brainiac answer alone.\n\nStreamed."));
    verify(strong, never()).generate(any(), anyString(), anyString());

    when(strong.streams()).thenReturn(false);
    when(strong.generate(decision, SID, PROMPT)).thenReturn("Whole.");
    final String text = streamed();
    assertTrue(text.startsWith("> Asking …\n> Only 0 of 0 panel members answered"), text);
    assertTrue(text.endsWith("\n\nWhole."), text);
  }

  @Test
  @DisplayName("while pictures or music are being made gives the brainiac answer, asking no panel")
  void held() {
    when(panel.held()).thenReturn(true);
    when(strong.generate(decision, SID, PROMPT)).thenReturn("Plain.");
    assertEquals(
        "> Fusion is not offered while pictures or music are being made;"
            + " this is the brainiac answer alone.\n\nPlain.",
        handler.answer(decision, SID, PROMPT));
    verify(panel, never()).members();
  }

  @Test
  @DisplayName(
      "an interrupted member is left out as failed and the interrupt flag kept in its thread")
  void interruptedMember() {
    final FusionPanel.Member interrupted =
        new FusionPanel.Member(
            "int",
            prompt -> {
              throw new InterruptedException("stop");
            });
    when(panel.members()).thenReturn(List.of(member("a", "A"), member("b", "B"), interrupted));
    assertTrue(streamed().contains("> int left out: failed\n"));
  }
}
