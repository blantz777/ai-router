package com.lantz.airouter.tools;

import com.lantz.airouter.agents.CoderAgent;
import com.lantz.airouter.agents.PlannerAgent;
import com.lantz.airouter.utils.ToolUtils;
import com.lantz.protocol.interfaces.ProgressContext;
import java.util.UUID;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * MCP tool: {@code generate_with_plan}.
 *
 * <p>Full multi-agent code generation: Planner decomposes the description into a numbered
 * implementation plan, Coder implements it step by step, then both Critics review the output in
 * parallel via {@link ToolUtils#parallelCriticReview}.
 *
 * <p>The {@link PlannerAgent} lives here rather than in {@link ToolUtils} because it is only
 * required by this tool.
 */
@Component
public class GenerateWithPlanTool {

  private static final Logger log = LoggerFactory.getLogger(GenerateWithPlanTool.class);

  private final PlannerAgent plannerAgent;
  private final CoderAgent coderAgent;
  private final ToolUtils toolUtils;

  /**
   * Creates a {@code GenerateWithPlanTool} with the agents required for the full planning pipeline.
   *
   * @param plannerAgent decomposes descriptions into numbered implementation plans
   * @param coderAgent implements the plan step by step
   * @param toolUtils shared pipeline utilities (parallel critic review, stream collection)
   */
  public GenerateWithPlanTool(
      final PlannerAgent plannerAgent, final CoderAgent coderAgent, final ToolUtils toolUtils) {
    this.plannerAgent = plannerAgent;
    this.coderAgent = coderAgent;
    this.toolUtils = toolUtils;
  }

  /**
   * Runs the Planner → Coder → parallel Critics pipeline.
   *
   * @param description feature or task description to implement
   * @return plan, generated code, and both critic reviews
   * @throws IllegalArgumentException if {@code description} is blank
   */
  public String generateWithPlan(String description) {
    if (description == null || description.isBlank()) {
      throw new IllegalArgumentException("'description' is required.");
    }
    String memoryKey = "tool:plan:" + UUID.randomUUID();
    log.info("GenerateWithPlanTool.generateWithPlan: memoryKey={}", memoryKey);
    // Capture the progress sink on this thread before any sub-calls that may run on other threads.
    Consumer<String> progress = ProgressContext.get();

    progress.accept("⏳ Planning implementation…");
    String plan =
        plannerAgent.plan(
            memoryKey,
            "Break down this feature into a clear, numbered implementation plan:\n\n"
                + description);

    progress.accept("⏳ Generating code from plan…");
    String code =
        ToolUtils.collectStream(
            coderAgent.code(
                memoryKey,
                "Implement the following plan step by step:\n\n"
                    + plan
                    + "\n\nOriginal requirement: "
                    + description));

    progress.accept("⏳ Critics reviewing in parallel…");
    String criticReport = toolUtils.parallelCriticReview(memoryKey, code, progress);

    return """
                ## Plan

                %s

                ---

                ## Generated Code

                %s

                ---

                %s
                """
        .formatted(plan, code, criticReport);
  }

  /**
   * Returns {@code true} if the prompt requests planner-guided code generation.
   *
   * @param prompt the user prompt to test
   * @return {@code true} if the prompt is a generate-with-plan request
   */
  public static boolean isGenerateWithPlanRequest(final String prompt) {
    if (prompt == null || prompt.isBlank()) return false;
    final String lower = prompt.toLowerCase();
    return lower.contains("generate_with_plan")
        || lower.contains("generate with a plan")
        || lower.contains("implement with a plan")
        || lower.contains("build with a plan")
        || lower.contains("create with a plan");
  }
}
