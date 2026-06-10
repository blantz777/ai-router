package com.lantz.airouter.tools;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.lantz.airouter.TestTokenStream;
import com.lantz.airouter.agents.CoderAgent;
import com.lantz.airouter.agents.PlannerAgent;
import com.lantz.airouter.utils.ClusterTools;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
@DisplayName("GenerateWithPlanTool")
class GenerateWithPlanToolTest {

  @Mock private PlannerAgent plannerAgent;
  @Mock private CoderAgent coderAgent;
  @Mock private ClusterTools clusterTools;
  private GenerateWithPlanTool tool;

  @BeforeEach
  void setUp() {
    tool = new GenerateWithPlanTool(plannerAgent, coderAgent, clusterTools);
  }

  @Test
  @DisplayName("produces plan + code + critic report")
  void producesPlanAndCode() {
    when(plannerAgent.plan(any(), any())).thenReturn("the plan");
    when(coderAgent.code(any(), any())).thenReturn(TestTokenStream.of("the code"));
    when(clusterTools.parallelCriticReview(any(), any(), any())).thenReturn("critic report");

    String result = tool.generateWithPlan("A REST API");

    assertAll(
        () -> assertTrue(result.contains("the plan")),
        () -> assertTrue(result.contains("the code")),
        () -> assertTrue(result.contains("critic report")));
  }

  @Test
  @DisplayName("throws on null description")
  void throwsOnNull() {
    assertThrows(IllegalArgumentException.class, () -> tool.generateWithPlan(null));
  }

  @Test
  @DisplayName("throws on blank description")
  void throwsOnBlank() {
    assertThrows(IllegalArgumentException.class, () -> tool.generateWithPlan("   "));
  }
}
