package com.lantz.airouter.utils;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.lantz.airouter.TestTokenStream;
import com.lantz.airouter.agents.CoderAgent;
import com.lantz.airouter.agents.Critic1Agent;
import com.lantz.airouter.agents.Critic2Agent;
import com.lantz.airouter.agents.FastAgent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
@DisplayName("ClusterTools")
class ClusterToolsTest {

  @Mock private CoderAgent coderAgent;
  @Mock private Critic1Agent critic1Agent;
  @Mock private Critic2Agent critic2Agent;
  @Mock private FastAgent fastAgent;

  private ClusterTools clusterTools;

  @BeforeEach
  void setUp() {
    clusterTools = new ClusterTools(coderAgent, critic1Agent, critic2Agent, fastAgent);
  }

  // ── collectStream ─────────────────────────────────────────────────────────

  @Nested
  @DisplayName("collectStream")
  class CollectStream {

    @Test
    @DisplayName("assembles tokens into a single string")
    void assemblesTokens() {
      String result = ClusterTools.collectStream(TestTokenStream.of("hello world"));
      assertEquals("hello world", result);
    }

    @Test
    @DisplayName("returns empty string for empty stream")
    void emptyStream() {
      String result = ClusterTools.collectStream(TestTokenStream.of(""));
      assertEquals("", result);
    }
  }

  // ── runReviewPipeline ─────────────────────────────────────────────────────

  @Nested
  @DisplayName("runReviewPipeline")
  class RunReviewPipeline {

    @Test
    @DisplayName("combines coder and critic output into a report")
    void combinesOutput() {
      when(coderAgent.code(any(), any())).thenReturn(TestTokenStream.of("coder output"));
      when(critic1Agent.review(any(), any())).thenReturn(TestTokenStream.of("critic1 output"));
      when(critic2Agent.review(any(), any())).thenReturn(TestTokenStream.of("critic2 output"));

      String result = clusterTools.runReviewPipeline("int x = 1;", "key");

      assertAll(
          () -> assertTrue(result.contains("coder output")),
          () -> assertTrue(result.contains("critic1 output")),
          () -> assertTrue(result.contains("critic2 output")));
    }
  }

  // ── parallelCriticReview ──────────────────────────────────────────────────

  @Nested
  @DisplayName("parallelCriticReview")
  class ParallelCriticReview {

    @Test
    @DisplayName("merges both critic results")
    void mergesBothCritics() {
      when(critic1Agent.review(any(), any())).thenReturn(TestTokenStream.of("c1"));
      when(critic2Agent.review(any(), any())).thenReturn(TestTokenStream.of("c2"));

      String result = clusterTools.parallelCriticReview("key", "int x = 1;");

      assertAll(() -> assertTrue(result.contains("c1")), () -> assertTrue(result.contains("c2")));
    }

    @Test
    @DisplayName("gracefully handles critic 1 failure")
    void critic1Failure() {
      when(critic1Agent.review(any(), any())).thenThrow(new RuntimeException("timeout"));
      when(critic2Agent.review(any(), any())).thenReturn(TestTokenStream.of("c2"));

      String result = clusterTools.parallelCriticReview("key", "int x = 1;");

      assertAll(
          () -> assertTrue(result.contains("unavailable")),
          () -> assertTrue(result.contains("c2")));
    }

    @Test
    @DisplayName("gracefully handles critic 2 failure")
    void critic2Failure() {
      when(critic1Agent.review(any(), any())).thenReturn(TestTokenStream.of("c1"));
      when(critic2Agent.review(any(), any())).thenThrow(new RuntimeException("timeout"));

      String result = clusterTools.parallelCriticReview("key", "int x = 1;");

      assertAll(
          () -> assertTrue(result.contains("c1")),
          () -> assertTrue(result.contains("unavailable")));
    }
  }

  // ── escapeBraces ─────────────────────────────────────────────────────────

  @Nested
  @DisplayName("escapeBraces")
  class EscapeBraces {

    @Test
    @DisplayName("escapes double braces")
    void escapesBraces() {
      String result = ClusterTools.escapeBraces("{{hello}} {{world}}");
      assertEquals("{ {hello} } { {world} }", result);
    }

    @Test
    @DisplayName("leaves text without braces unchanged")
    void noChange() {
      String result = ClusterTools.escapeBraces("no braces here");
      assertEquals("no braces here", result);
    }
  }
}
