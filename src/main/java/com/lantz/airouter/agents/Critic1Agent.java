package com.lantz.airouter.agents;

import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.SystemMessage;
import dev.langchain4j.service.TokenStream;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.spring.AiService;
import dev.langchain4j.service.spring.AiServiceWiringMode;

/**
 * LangChain4j AI service for correctness-focused code review.
 *
 * <p>Backed by {@code qwen2.5:7b} on M4 Mini (10.0.1.251:11434). Focuses on logic bugs, edge cases,
 * null-pointer risks, and incorrect input assumptions. Runs in parallel with {@link Critic2Agent}
 * during the review pipeline.
 *
 * <p>The model does not support the Ollama tools API, so no {@code @Tool} wiring is included.
 *
 * <p>Session memory is bounded by a {@code TokenWindowChatMemory} (4 096 tokens) defined in {@link
 * com.lantz.airouter.memory.ChatMemoryConfig#critic1MemoryProvider}.
 */
@AiService(
    wiringMode = AiServiceWiringMode.EXPLICIT,
    chatModel = "critic1Model",
    streamingChatModel = "critic1StreamingModel",
    chatMemoryProvider = "critic1MemoryProvider"
    // qwen2.5:7b does not support the Ollama tools API — no tools here
    )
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
}
