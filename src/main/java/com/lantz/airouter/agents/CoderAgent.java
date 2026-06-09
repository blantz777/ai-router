package com.lantz.airouter.agents;

import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.SystemMessage;
import dev.langchain4j.service.TokenStream;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.spring.AiService;
import dev.langchain4j.service.spring.AiServiceWiringMode;

/**
 * LangChain4j AI service for code generation, refactoring, and implementation tasks.
 *
 * <p>Backed by {@code qwen2.5-coder:7b} on the 2018 Mac Mini (10.0.1.248:11434). The model does not
 * support the Ollama tools API, so no {@code @Tool} wiring is included.
 *
 * <p>The {@code coderRetriever} uses the highest precision threshold ({@code minScore=0.75}, {@code
 * maxResults=5}) because near-miss RAG chunks with subtly different semantics produce incorrect
 * code.
 *
 * <p>Session memory is bounded by a {@code TokenWindowChatMemory} (6 144 tokens) defined in {@link
 * com.lantz.airouter.memory.ChatMemoryConfig#coderMemoryProvider}.
 */
@AiService(
    wiringMode = AiServiceWiringMode.EXPLICIT,
    streamingChatModel = "coderStreamingModel",
    chatMemoryProvider = "coderMemoryProvider",
    contentRetriever = "coderRetriever"
    // qwen2.5-coder:7b does not support the Ollama tools API — no tools here
    // coderRetriever: minScore=0.75, maxResults=5 — highest threshold so only
    // precise code-context chunks are injected (near-misses produce wrong code)
    )
@SystemMessage(
    """
        You are an expert Java developer. Write clean, well-structured code that follows
        SOLID principles and modern Java idioms (Java 21). Include brief inline comments
        only where the logic is non-obvious. If the user specifies a different language,
        follow its conventions instead.
        """)
public interface CoderAgent {
  /**
   * Generates or refactors code according to the given specification.
   *
   * @param sessionId LangChain4j memory key for conversation continuity
   * @param specification feature description, implementation plan, or code to refactor
   * @return generated or improved source code
   */
  TokenStream code(@MemoryId String sessionId, @UserMessage String specification);
}
