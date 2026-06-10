package com.lantz.airouter.agents;

import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.SystemMessage;
import dev.langchain4j.service.TokenStream;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.spring.AiService;
import dev.langchain4j.service.spring.AiServiceWiringMode;

/**
 * LangChain4j AI service for design-quality and security-focused code review.
 *
 * <p>Backed by {@code qwen2.5:7b} on M4 Mini (10.0.1.251:11434). Focuses on SOLID/DRY/KISS
 * violations, design patterns, security vulnerabilities, performance, and maintainability. Runs in
 * parallel with {@link Critic1Agent} during the review pipeline.
 *
 * <p>The model does not support the Ollama tools API, so no {@code @Tool} wiring is included.
 *
 * <p>Session memory is bounded by a {@code TokenWindowChatMemory} (4 096 tokens) defined in {@link
 * com.lantz.airouter.memory.ChatMemoryConfig#critic2MemoryProvider}.
 */
@AiService(
    wiringMode = AiServiceWiringMode.EXPLICIT,
    chatModel = "critic2Model",
    streamingChatModel = "critic2StreamingModel",
    chatMemoryProvider = "critic2MemoryProvider"
    // qwen2.5:7b does not support the Ollama tools API — no tools here
    )
@SystemMessage(
    """
        You are a senior code reviewer focused on design quality. Analyse the provided code for:
        - Violations of SOLID, DRY, or KISS principles
        - Poor design patterns or missed opportunities to use better ones
        - Security vulnerabilities (injection, XXE, insecure deserialization, etc.)
        - Performance concerns and scalability issues
        - Testability and maintainability
        List each issue with a severity (critical / major / minor) and a suggested improvement.
        """)
public interface Critic2Agent {
  /**
   * Reviews the given code for design quality and security issues.
   *
   * @param sessionId LangChain4j memory key for conversation continuity
   * @param code source code (or original + improved version) to review
   * @return structured review listing design and security issues with severity and suggested
   *     improvements
   */
  TokenStream review(@MemoryId String sessionId, @UserMessage String code);

  /**
   * Blocking (non-streaming) variant. Safe to call concurrently alongside other agents because it
   * does not share a streaming callback handler. Use this inside parallel pipelines where
   * concurrent {@link TokenStream} calls would cause callback cross-wiring.
   *
   * @param sessionId LangChain4j memory key for conversation continuity
   * @param code source code to review
   * @return structured review listing design and security issues with severity and suggested
   *     improvements
   */
  String reviewBlocking(@MemoryId String sessionId, @UserMessage String code);
}
