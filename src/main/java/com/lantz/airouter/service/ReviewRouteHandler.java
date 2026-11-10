package com.lantz.airouter.service;

import com.lantz.airouter.agents.Critic1Agent;
import com.lantz.airouter.agents.Critic2Agent;
import com.lantz.airouter.utils.ToolUtils;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** {@code review} → {@link Critic1Agent} and {@link Critic2Agent} in parallel. */
@Component
public class ReviewRouteHandler implements RouteHandler {

  private static final Logger log = LoggerFactory.getLogger(ReviewRouteHandler.class);

  /**
   * Runs the two critics. Virtual threads, not the common ForkJoinPool: a critic blocks on a
   * network call for up to minutes, which would starve everything else sharing the common pool.
   */
  private static final ExecutorService CRITIC_EXECUTOR =
      Executors.newVirtualThreadPerTaskExecutor();

  private final Critic1Agent critic1Agent;
  private final Critic2Agent critic2Agent;

  /**
   * Creates the handler.
   *
   * @param critic1Agent the correctness critic
   * @param critic2Agent the design/security critic
   */
  public ReviewRouteHandler(final Critic1Agent critic1Agent, final Critic2Agent critic2Agent) {
    this.critic1Agent = critic1Agent;
    this.critic2Agent = critic2Agent;
  }

  @Override
  public Role role() {
    return Role.REVIEW;
  }

  @Override
  public String label() {
    return "Critic1+2 (parallel)";
  }

  @Override
  public String answer(final RouteDecision decision, final String sid, final String prompt) {
    return parallelCriticReview(sid, prompt);
  }

  /**
   * Runs {@link Critic1Agent} (correctness) and {@link Critic2Agent} (design/security) concurrently
   * and merges their reports into a single Markdown string.
   *
   * <p>Total latency is bounded by the slower critic, not their sum. Each critic keeps its own
   * memory ({@code sid:c1}, {@code sid:c2}): running two agents at once on one memory id
   * interleaves their writes, and the critics' small window (their models run at 8 192 tokens)
   * would otherwise trim the conversation every other agent shares. A failing critic yields a note
   * in its section instead of failing the whole review.
   *
   * @param sessionId the session ID used for agent memory
   * @param code the code to review
   * @return a Markdown string with both critics' reports separated by a horizontal rule
   */
  public String parallelCriticReview(final String sessionId, final String code) {
    final CompletableFuture<String> c1 =
        CompletableFuture.supplyAsync(
                () -> ToolUtils.collectStream(critic1Agent.review(sessionId + ":c1", code)),
                CRITIC_EXECUTOR)
            .exceptionally(e -> criticFailed(1, sessionId, e));
    final CompletableFuture<String> c2 =
        CompletableFuture.supplyAsync(
                () -> ToolUtils.collectStream(critic2Agent.review(sessionId + ":c2", code)),
                CRITIC_EXECUTOR)
            .exceptionally(e -> criticFailed(2, sessionId, e));
    return """
                ## Critic 1 — Correctness & Bug Review

                %s

                ---

                ## Critic 2 — Design Quality & Security Review

                %s
                """
        .formatted(c1.join(), c2.join());
  }

  private static String criticFailed(final int critic, final String sid, final Throwable e) {
    log.warn("Review: critic {} failed session={}", critic, sid, e);
    return "_Critic " + critic + " could not complete this review._";
  }
}
