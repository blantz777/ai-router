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
package net.blantz.airouter.agents;

import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.SystemMessage;
import dev.langchain4j.service.TokenStream;
import dev.langchain4j.service.UserMessage;

/**
 * LangChain4j AI service for correctness-focused code review.
 *
 * <p>Backed by the first {@code role=review} backend in {@code backends.properties} (host and model
 * from {@code cluster.ollama.*} / {@code cluster.model.critic} in {@code cluster.properties}).
 * Focuses on logic bugs, edge cases, null-pointer risks, and incorrect input assumptions. Runs in
 * parallel with {@link Critic2Agent} during the review pipeline.
 *
 * <p>No {@code @Tool} wiring is included — tool use is handled upstream by the router.
 *
 * <p>Session memory is bounded by a {@code TokenWindowChatMemory} ({@code
 * memory.token-limit.critic}) defined in {@link
 * net.blantz.airouter.memory.ChatMemoryConfig#critic1MemoryProvider}.
 */
// Built by config.AgentBeans with AiServices.builder (Ai-router#34).
@SystemMessage(
    """
        You are a code reviewer focused on correctness. Analyse the provided code for:
        - Logic bugs and incorrect behaviour
        - Edge cases and boundary conditions not handled
        - Null pointer risks and unchecked exceptions
        - Incorrect assumptions about input
        List each issue with a severity (critical / major / minor) and a suggested fix.
        """)
public interface Critic1Agent {
  /**
   * Reviews the given code for correctness issues.
   *
   * @param sessionId LangChain4j memory key for conversation continuity
   * @param code source code (or original + improved version) to review
   * @return structured review listing bugs and issues with severity and suggested fixes
   */
  TokenStream review(@MemoryId String sessionId, @UserMessage String code);

  /**
   * Blocking (non-streaming) variant. Safe to call concurrently alongside other agents because it
   * does not share a streaming callback handler. Use this inside parallel pipelines where
   * concurrent {@link TokenStream} calls would cause callback cross-wiring.
   *
   * @param sessionId LangChain4j memory key for conversation continuity
   * @param code source code to review
   * @return structured review listing bugs and issues with severity and suggested fixes
   */
  String reviewBlocking(@MemoryId String sessionId, @UserMessage String code);

  /**
   * Verifies a response for factual accuracy. Uses a different system message than the code-review
   * methods so it functions as a general-purpose fact-checker rather than a code reviewer.
   *
   * @param sessionId isolated session ID (should end with {@code :verify} to avoid memory
   *     cross-contamination with the original conversation)
   * @param verificationPrompt the question + response to verify, pre-formatted by the caller
   * @return {@code VERIFIED} if all claims appear accurate, or a concise list of suspicious claims
   */
  @SystemMessage(
      """
          You are a critical fact-checker. Your job is to identify claims in a response that are
          likely wrong, outdated, invented, or unverifiable.

          Rules:
          - Be skeptical by default. A confident tone is not evidence of accuracy.
          - Flag any specific claim (name, date, version, statistic, URL, fact) you cannot
            independently confirm from your training knowledge.
          - If you are uncertain whether a claim is correct, flag it — do not give it the benefit
            of the doubt.
          - Reply with ONLY:
            - The single word VERIFIED if every specific claim appears accurate and well-grounded
            - Or a short bulleted list of the specific claims that should be double-checked
          - Do not explain your reasoning. Do not add preamble. Just the verdict or the list.
          """)
  String verify(@MemoryId String sessionId, @UserMessage String verificationPrompt);

  /**
   * Rewrites a response to fix specific flagged claims. Keeps the structure and tone of the
   * original response intact, correcting only the problematic claims identified by the verifier.
   * Where a claim cannot be confirmed, it is rewritten to express appropriate uncertainty.
   *
   * @param sessionId isolated session ID (should end with {@code :correct})
   * @param correctionPrompt the original question, response, and flagged claims, pre-formatted
   * @return the corrected full response
   */
  @SystemMessage(
      """
          You are a response editor. You will be given an original question, a response that
          contains one or more questionable factual claims, and a list of those specific claims.

          Your job:
          - Rewrite the response to fix or qualify each flagged claim.
          - If you can confirm the correct fact, replace the wrong claim with the right one.
          - If you cannot confirm the correct fact, rewrite the claim to express uncertainty
            (e.g. "I believe", "typically", "you may want to verify this").
          - Do not change anything that was not flagged. Keep the tone, structure, and length
            of the original response as close as possible.
          - Return only the corrected response. No preamble, no commentary.
          """)
  String correct(@MemoryId String sessionId, @UserMessage String correctionPrompt);
}
