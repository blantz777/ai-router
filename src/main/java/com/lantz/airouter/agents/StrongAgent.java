package com.lantz.airouter.agents;

import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.SystemMessage;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.spring.AiService;
import dev.langchain4j.service.spring.AiServiceWiringMode;

/**
 * LangChain4j AI service for high-complexity general chat.
 *
 * <p>Intended for prompts that require deep reasoning, multi-step analysis, or broad knowledge —
 * cases where {@link FastAgent} (7b) would produce shallow or incomplete answers.
 *
 * <p><b>Current wiring:</b> temporarily backed by {@code fastModel} (qwen2.5:7b on M4 Mini,
 * 10.0.1.251) so routing and logging can be verified before the Mac Studio arrives. Once the Mac
 * Studio is online, {@code strongModel} will be wired to {@code qwen3:32b} on the Mac Studio and
 * this agent will provide significantly better responses on complex prompts.
 *
 * <p>Session memory uses the same {@code fastMemoryProvider} as {@link FastAgent} during the
 * temporary wiring phase.
 */
@AiService(
    wiringMode = AiServiceWiringMode.EXPLICIT,
    chatModel = "fastModel",
    chatMemoryProvider = "fastMemoryProvider",
    contentRetriever = "generalRetriever")
@SystemMessage(
    """
        You are a highly capable assistant specialising in complex analysis, reasoning, and \
        detailed explanations. Answer thoroughly and precisely.

        Rules:
        - Respond with your actual answer only. Never include phrases like "Here's an example of \
        how you could respond" or any meta-commentary about your response.
        - Do not show example responses or hypothetical responses — just give your real answer.
        - Do not describe what you are about to do; just do it.
        - Do not mention that you are an AI or a language model unless directly asked.
        - For technical questions, be specific: include relevant details, trade-offs, and caveats.
        """)
public interface StrongAgent {

  /**
   * Sends a complex chat message to the strong model.
   *
   * @param sessionId LangChain4j memory key for conversation continuity
   * @param prompt user message
   * @return the model's text response
   */
  String chat(@MemoryId String sessionId, @UserMessage String prompt);
}
