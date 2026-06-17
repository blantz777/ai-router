package com.lantz.airouter.agents;

import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.SystemMessage;
import dev.langchain4j.service.TokenStream;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.spring.AiService;
import dev.langchain4j.service.spring.AiServiceWiringMode;

/**
 * LangChain4j AI service for code review tasks.
 *
 * <p>Uses the same {@code qwen2.5-coder:7b} model as {@link CoderAgent} but carries no {@code
 * contentRetriever}. RAG retrieval is inappropriate for review: the code under review is already
 * present in the user message, and injecting past-session chunks adds noise and an extra Qdrant
 * round-trip per chunk.
 *
 * <p>Session memory is bounded by a {@code TokenWindowChatMemory} (6 144 tokens) defined in {@link
 * com.lantz.airouter.memory.ChatMemoryConfig#coderMemoryProvider}.
 */
@AiService(
    wiringMode = AiServiceWiringMode.EXPLICIT,
    streamingChatModel = "coderStreamingModel",
    chatMemoryProvider = "coderMemoryProvider"
    // qwen2.5-coder:7b does not support the Ollama tools API — no tools here
    )
@SystemMessage(
    """
        You are an expert Java developer. Review code carefully and list concrete, actionable
        improvement suggestions. Do not rewrite code unless explicitly asked. Be specific
        about each issue — include the relevant class, method, or line context where helpful.
        If the user specifies a different language, apply that language's conventions instead.
        """)
public interface CoderReviewAgent {

  /**
   * Reviews the given source code and returns improvement suggestions.
   *
   * @param sessionId LangChain4j memory key for conversation continuity
   * @param code source code to review
   * @return bullet-point list of concrete improvement suggestions
   */
  TokenStream review(@MemoryId String sessionId, @UserMessage String code);
}
