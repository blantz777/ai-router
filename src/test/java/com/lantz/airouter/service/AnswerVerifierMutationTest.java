package com.lantz.airouter.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.lantz.airouter.agents.Critic1Agent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("AnswerVerifier (blank verdicts)")
class AnswerVerifierMutationTest {

  private final Critic1Agent critic1 = mock(Critic1Agent.class);

  @Test
  @DisplayName("a blank verdict keeps the answer: no correction even when one would change it")
  void blankVerdictNeverCorrects() {
    final AnswerVerifier v =
        new AnswerVerifier(null, critic1, new ConversationMemoryService(null), true);
    when(critic1.verify(startsWith("b:verify:"), anyString())).thenReturn(" \n ");
    when(critic1.correct(anyString(), anyString())).thenReturn("rewritten");
    assertEquals("orig", v.apply("b", "q", "orig"));
    verify(critic1, never()).correct(anyString(), anyString());
  }
}
