package com.lantz.airouter.agents;

import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.SystemMessage;
import dev.langchain4j.service.UserMessage;

/**
 * LangChain4j AI service for high-complexity general chat.
 *
 * <p>Intended for prompts that require deep reasoning, multi-step analysis, or broad knowledge —
 * cases where {@link FastAgent} (7b) would produce shallow or incomplete answers.
 *
 * <p>Backed by {@code qwen3:32b} on the Mac Studio M1 Ultra (64GB). Uses the {@code /no_think}
 * directive for direct, fast responses without chain-of-thought output.
 *
 * <p>Wired programmatically in {@code ClusterConfig} so that the set of LangChain4j-callable tools
 * can be derived dynamically from {@link com.lantz.airouter.utils.ClusterMcpTools#llmTools()}.
 */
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
        - Never invent specific facts: do not fabricate names, dates, version numbers, URLs, \
        statistics, or technical details you are not certain of. If you do not know something \
        with confidence, say so directly rather than guessing.
        - For any factual claim you are not fully certain of, qualify it explicitly — use phrases \
        like "I believe", "typically", or "you may want to verify this" rather than stating \
        uncertain facts as definitive truth.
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
