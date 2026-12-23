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
 * LangChain4j AI service for design-quality and security-focused code review.
 *
 * <p>Backed by the second {@code role=review} backend in {@code backends.properties} (host and
 * model from {@code cluster.ollama.*} / {@code cluster.model.critic} in {@code
 * cluster.properties}). Focuses on SOLID/DRY/KISS violations, design patterns, security
 * vulnerabilities, performance, and maintainability. Runs in parallel with {@link Critic1Agent}
 * during the review pipeline.
 *
 * <p>No {@code @Tool} wiring is included — tool use is handled upstream by the router.
 *
 * <p>Session memory is bounded by a {@code TokenWindowChatMemory} ({@code
 * memory.token-limit.critic}) defined in {@link
 * net.blantz.airouter.memory.ChatMemoryConfig#critic2MemoryProvider}.
 */
// Built by config.AgentBeans with AiServices.builder (Ai-router#34).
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
