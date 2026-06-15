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
 * <p>Backed by {@code qwen3:30b-a3b} on the Mac Studio M2 Max (10.0.1.247). The MoE architecture
 * delivers 20-30 tok/s while matching or exceeding dense 30B reasoning quality. Thinking mode
 * (chain-of-thought) is available via the {@code /think} system prompt directive when needed.
 */
@AiService(
    wiringMode = AiServiceWiringMode.EXPLICIT,
    chatModel = "strongModel",
    chatMemoryProvider = "strongMemoryProvider",
    contentRetriever = "generalRetriever",
    tools = "webSearchTool")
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
        - If your knowledge or the provided context is incomplete or one-sided, use the available \
        web search tool to gather additional information before answering.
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
