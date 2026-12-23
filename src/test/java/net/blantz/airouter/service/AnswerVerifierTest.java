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

import java.util.List;
import net.blantz.airouter.agents.Critic1Agent;
import net.blantz.airouter.config.LogCapture;
import net.blantz.airouter.memory.SessionMemoryStore;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
@DisplayName("AnswerVerifier")
class AnswerVerifierTest {

  @Mock private Critic1Agent critic1Agent;
  @Mock private GroqService groq;

  private final ConversationMemoryService noMemory = new ConversationMemoryService(null);

  private AnswerVerifier critic1Verifier() {
    return new AnswerVerifier(null, critic1Agent, noMemory, true);
  }

  private AnswerVerifier groqVerifier() {
    when(groq.isEnabled()).thenReturn(true);
    return new AnswerVerifier(groq, critic1Agent, noMemory, true);
  }

  @Nested
  @DisplayName("apply (verify, then correct)")
  class Apply {

    @Test
    @DisplayName("VERIFIED verdict returns original response unchanged")
    void verifiedReturnsOriginal() {
      when(critic1Agent.verify(startsWith("s1:verify:"), anyString())).thenReturn("VERIFIED");
      assertEquals(
          "Entropy is disorder.", critic1Verifier().apply("s1", "q", "Entropy is disorder."));
      verify(critic1Agent).verify(startsWith("s1:verify:"), contains("Entropy is disorder."));
    }

    @Test
    @DisplayName("a blank or null verdict counts as verified: the answer is kept, not rewritten")
    void blankVerdictVerified() {
      when(critic1Agent.verify(startsWith("a:verify:"), anyString())).thenReturn("  ");
      when(critic1Agent.verify(startsWith("b:verify:"), anyString())).thenReturn(null);
      when(critic1Agent.verify(startsWith("c:verify:"), anyString())).thenReturn(" \n ");
      // A correction pass, were it wrongly run, would visibly change the answer.
      lenient().when(critic1Agent.correct(anyString(), anyString())).thenReturn("rewritten");
      AnswerVerifier v = critic1Verifier();
      assertAll(
          () -> assertEquals("orig", v.apply("a", "q", "orig")),
          () -> assertEquals("orig", v.apply("b", "q", "orig")),
          () -> assertEquals("orig", v.apply("c", "q", "orig")));
      verify(critic1Agent, never()).correct(anyString(), anyString());
    }

    @Test
    @DisplayName("non-VERIFIED verdict triggers correction pass and returns corrected response")
    void correctionApplied() {
      when(critic1Agent.verify(startsWith("s2:verify:"), anyString()))
          .thenReturn("The probability formula cited may be inaccurate.");
      when(critic1Agent.correct(startsWith("s2:correct:"), contains("Flagged claims")))
          .thenReturn("Tunneling happens, though the exact formula should be verified.");
      assertTrue(critic1Verifier().apply("s2", "q", "Tunneling happens.").contains("formula"));
    }

    @Test
    @DisplayName("verify and correct run on one-shot memory ids that are deleted afterwards")
    void oneShotMemoryDeleted() {
      SessionMemoryStore store = spy(new SessionMemoryStore(30));
      AnswerVerifier v =
          new AnswerVerifier(null, critic1Agent, new ConversationMemoryService(store), true);
      when(critic1Agent.verify(startsWith("s5:verify:"), anyString())).thenReturn("bad claim");
      when(critic1Agent.correct(startsWith("s5:correct:"), anyString())).thenReturn("fixed");

      assertAll(
          () -> assertEquals("fixed", v.apply("s5", "q", "original")),
          () -> verify(store).deleteMessages(startsWith("s5:verify:")),
          () -> verify(store).deleteMessages(startsWith("s5:correct:")));
    }

    @Test
    @DisplayName("correction pass returning empty or null falls back to original response")
    void correctionEmptyFallsBack() {
      when(critic1Agent.verify(anyString(), anyString())).thenReturn("bad claim");
      when(critic1Agent.correct(startsWith("e:correct:"), anyString())).thenReturn("");
      when(critic1Agent.correct(startsWith("n:correct:"), anyString())).thenReturn(null);
      AnswerVerifier v = critic1Verifier();
      assertAll(
          () -> assertEquals("original", v.apply("e", "q", "original")),
          () -> assertEquals("original", v.apply("n", "q", "original")));
    }

    @Test
    @DisplayName("correction pass exception falls back to original response")
    void correctionExceptionFallsBack() {
      when(critic1Agent.verify(anyString(), anyString())).thenReturn("bad claim");
      when(critic1Agent.correct(anyString(), anyString()))
          .thenThrow(new RuntimeException("correction down"));
      assertEquals("original", critic1Verifier().apply("s2c", "q", "original"));
    }

    @Test
    @DisplayName("verifier exception returns original response")
    void verifierExceptionReturnsOriginal() {
      when(critic1Agent.verify(anyString(), anyString()))
          .thenThrow(new RuntimeException("verifier down"));
      assertEquals("original answer", critic1Verifier().apply("s3", "q", "original answer"));
    }

    @Test
    @DisplayName("verify-strong=false skips verification entirely")
    void disabledSkipsVerification() {
      AnswerVerifier off = new AnswerVerifier(groq, critic1Agent, noMemory, false);
      assertAll(
          () -> assertFalse(off.isEnabled()),
          () -> assertEquals("direct answer", off.apply("s4", "q", "direct answer")),
          () -> assertNull(off.flags("s4", "q", "direct answer")));
      verifyNoInteractions(critic1Agent, groq);
    }

    @Test
    @DisplayName("Groq, when enabled, verifies and corrects instead of critic1")
    void groqVerifiesAndCorrects() {
      AnswerVerifier v = groqVerifier();
      when(groq.verify(anyString())).thenReturn("wrong year");
      when(groq.correct(contains("wrong year"))).thenReturn("fixed year");
      assertEquals("fixed year", v.apply("g", "q", "answer"));
      verifyNoInteractions(critic1Agent);
    }

    @Test
    @DisplayName("Groq VERIFIED keeps the answer")
    void groqVerified() {
      AnswerVerifier v = groqVerifier();
      when(groq.verify(anyString())).thenReturn("verified");
      assertEquals("answer", v.apply("g3", "q", "answer"));
      verifyNoInteractions(critic1Agent);
    }

    @Test
    @DisplayName("a disabled Groq bean falls back to critic1")
    void disabledGroqUsesCritic1() {
      when(groq.isEnabled()).thenReturn(false);
      when(critic1Agent.verify(startsWith("g4:verify:"), anyString())).thenReturn("VERIFIED");
      assertEquals(
          "a", new AnswerVerifier(groq, critic1Agent, noMemory, true).apply("g4", "q", "a"));
    }
  }

  @Nested
  @DisplayName("flags (check only, for streamed answers)")
  class Flags {

    @Test
    @DisplayName("flagged claims are returned stripped")
    void flagged() {
      when(critic1Agent.verify(startsWith("st:verify:"), contains("Answer.")))
          .thenReturn(" Date is wrong. ");
      assertEquals("Date is wrong.", critic1Verifier().flags("st", "q", "Answer."));
      verify(critic1Agent, never()).correct(anyString(), anyString());
    }

    @Test
    @DisplayName("a verified or failed check flags nothing")
    void noFlags() {
      when(critic1Agent.verify(startsWith("a:verify:"), anyString())).thenReturn("VERIFIED");
      when(critic1Agent.verify(startsWith("b:verify:"), anyString()))
          .thenThrow(new RuntimeException("x"));
      AnswerVerifier v = critic1Verifier();
      assertAll(
          () -> assertNull(v.flags("a", "q", "Answer.")),
          () -> assertNull(v.flags("b", "q", "Answer.")));
    }

    @Test
    @DisplayName("Groq checks streamed answers when it is enabled")
    void groqFlags() {
      AnswerVerifier v = groqVerifier();
      when(groq.verify(anyString())).thenReturn("Check the year.");
      assertEquals("Check the year.", v.flags("gq", "q", "A."));
    }
  }

  @Nested
  @DisplayName("escalation of a flagged answer")
  class Escalation {

    @Test
    @DisplayName("a flagged answer is replaced by the escalated one; no correction runs")
    void escalated() {
      when(critic1Agent.verify(startsWith("e1:verify:"), anyString())).thenReturn("bad date");
      assertEquals(
          "cloud answer",
          critic1Verifier()
              .apply(
                  "e1", "q", "orig", flagged -> "bad date".equals(flagged) ? "cloud answer" : ""));
      verify(critic1Agent, never()).correct(anyString(), anyString());
    }

    @Test
    @DisplayName("a blank or failed escalation falls back to the correction pass")
    void fallsBack() {
      when(critic1Agent.verify(anyString(), anyString())).thenReturn("bad date");
      when(critic1Agent.correct(anyString(), anyString())).thenReturn("fixed");
      AnswerVerifier v = critic1Verifier();
      assertAll(
          () -> assertEquals("fixed", v.apply("e2", "q", "orig", flagged -> " ")),
          () -> assertEquals("fixed", v.apply("e3", "q", "orig", flagged -> null)),
          () ->
              assertEquals(
                  "fixed",
                  v.apply(
                      "e4",
                      "q",
                      "orig",
                      flagged -> {
                        throw new IllegalStateException("blocked");
                      })));
    }

    @Test
    @DisplayName("a verified answer is never escalated")
    void verifiedNotEscalated() {
      when(critic1Agent.verify(anyString(), anyString())).thenReturn("VERIFIED");
      assertEquals(
          "orig",
          critic1Verifier()
              .apply(
                  "e5",
                  "q",
                  "orig",
                  flagged -> {
                    throw new AssertionError("escalated");
                  }));
    }

    @Test
    @DisplayName("Groq blocked by the cloud gate: Critic 1 verifies instead")
    void groqBlocked() {
      when(groq.isEnabled()).thenReturn(true);
      when(groq.isBlocked()).thenReturn(true);
      when(critic1Agent.verify(anyString(), anyString())).thenReturn("VERIFIED");
      assertEquals(
          "orig", new AnswerVerifier(groq, critic1Agent, noMemory, true).apply("g", "q", "orig"));
      verify(groq, never()).verify(anyString());
    }
  }

  @Nested
  @DisplayName("what it logs")
  class Logging {

    private List<String> lines(final Runnable run) {
      try (LogCapture log = new LogCapture(AnswerVerifier.class)) {
        run.run();
        return log.lines();
      }
    }

    @Test
    @DisplayName("a flagged answer names the verifier that corrects it: Groq or critic1")
    void namesTheVerifier() {
      when(critic1Agent.verify(anyString(), anyString())).thenReturn("bad claim");
      when(critic1Agent.correct(anyString(), anyString())).thenReturn("fixed");
      final List<String> viaCritic = lines(() -> critic1Verifier().apply("l1", "q", "a"));
      final AnswerVerifier groqVerifier = groqVerifier();
      when(groq.verify(anyString())).thenReturn("bad claim");
      when(groq.correct(anyString())).thenReturn("fixed");
      final List<String> viaGroq = lines(() -> groqVerifier.apply("l2", "q", "a"));
      assertAll(
          () -> assertTrue(viaCritic.stream().anyMatch(l -> l.endsWith("correcting via critic1"))),
          () -> assertTrue(viaGroq.stream().anyMatch(l -> l.endsWith("correcting via Groq"))));
    }

    @Test
    @DisplayName("no escalation, or one that answers nothing, goes to the correction quietly")
    void blankEscalationIsNotAFailure() {
      when(critic1Agent.verify(anyString(), anyString())).thenReturn("bad claim");
      when(critic1Agent.correct(anyString(), anyString())).thenReturn("fixed");
      final List<String> none = lines(() -> critic1Verifier().apply("l3", "q", "a", null));
      final List<String> nothing = lines(() -> critic1Verifier().apply("l4", "q", "a", f -> null));
      assertAll(
          () -> assertTrue(none.stream().noneMatch(l -> l.contains("escalation"))),
          () -> assertTrue(nothing.stream().anyMatch(l -> l.contains("escalation answered blank"))),
          () -> assertTrue(nothing.stream().noneMatch(l -> l.contains("escalation failed"))));
    }

    @Test
    @DisplayName("a null verdict is a pass, not a failed verification")
    void nullVerdictIsVerified() {
      when(critic1Agent.verify(anyString(), anyString())).thenReturn(null);
      final List<String> lines = lines(() -> critic1Verifier().apply("l5", "q", "a"));
      assertAll(
          () -> assertTrue(lines.stream().anyMatch(l -> l.startsWith("Verification: VERIFIED"))),
          () -> assertTrue(lines.stream().noneMatch(l -> l.contains("verify pass failed"))));
    }

    @Test
    @DisplayName("a null correction is an empty one, not a failed one")
    void nullCorrectionIsEmpty() {
      when(critic1Agent.verify(anyString(), anyString())).thenReturn("bad claim");
      when(critic1Agent.correct(anyString(), anyString())).thenReturn(null);
      final List<String> lines = lines(() -> critic1Verifier().apply("l6", "q", "a"));
      assertAll(
          () -> assertTrue(lines.stream().anyMatch(l -> l.contains("correction returned empty"))),
          () -> assertTrue(lines.stream().noneMatch(l -> l.contains("correction failed"))));
    }
  }
}
