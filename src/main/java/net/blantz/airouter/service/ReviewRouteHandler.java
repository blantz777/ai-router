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

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import net.blantz.airouter.agents.Critic1Agent;
import net.blantz.airouter.agents.Critic2Agent;
import net.blantz.airouter.utils.ToolUtils;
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

  private static final String CRITIC1_HEADER = "## Critic 1 — Correctness & Bug Review\n\n";

  private static final String BETWEEN =
      "\n\n---\n\n## Critic 2 — Design Quality & Security Review\n\n";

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
    final CompletableFuture<String> c1 = critic(1, sessionId, code);
    final CompletableFuture<String> c2 = critic(2, sessionId, code);
    return CRITIC1_HEADER + c1.join() + BETWEEN + c2.join() + "\n";
  }

  @Override
  public boolean streams() {
    return true;
  }

  /**
   * Streams the review: Critic 1's report as it is written while Critic 2 runs in parallel, then
   * Critic 2's whole report. Same text as {@link #answer}.
   */
  @Override
  public void stream(
      final RouteDecision decision,
      final String sid,
      final String prompt,
      final Consumer<String> onText) {
    final CompletableFuture<String> c2 = critic(2, sid, prompt);
    onText.accept(CRITIC1_HEADER);
    try {
      StreamAwait.forward(critic1Agent.review(sid + ":c1", prompt), onText, "critic 1");
    } catch (RuntimeException e) {
      onText.accept(criticFailed(1, sid, e));
    }
    onText.accept(BETWEEN + c2.join() + "\n");
  }

  /**
   * Runs one critic on a virtual thread, as part of the request (its trace and span, Ai-router#32);
   * a failure becomes a short note in its section.
   */
  private CompletableFuture<String> critic(final int n, final String sid, final String code) {
    return CompletableFuture.supplyAsync(
            net.blantz.airouter.metrics.Spans.carrying(
                net.blantz.airouter.feedback.RequestTrace.carrying(
                    () ->
                        ToolUtils.collectStream(
                            n == 1
                                ? critic1Agent.review(sid + ":c1", code)
                                : critic2Agent.review(sid + ":c2", code)))),
            CRITIC_EXECUTOR)
        .exceptionally(e -> criticFailed(n, sid, e));
  }

  private static String criticFailed(final int critic, final String sid, final Throwable e) {
    log.warn("Review: critic {} failed session={}", critic, sid, e);
    return "_Critic " + critic + " could not complete this review._";
  }
}
