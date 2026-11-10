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
 * <p>Backed by the {@code role=code} backend in {@code backends.properties} (host and model from
 * {@code cluster.ollama.*} / {@code cluster.model.code} in {@code cluster.properties}).
 *
 * <p>No {@code @Tool} wiring is included — tool use is handled upstream by the router.
 *
 * <p>The {@code coderRetriever} adds the user's own code that matches the request (code search,
 * {@code cluster.code-search.context.*}); an unrelated request gets nothing added.
 *
 * <p>Session memory is bounded by a {@code TokenWindowChatMemory} ({@code
 * memory.token-limit.coder}) defined in {@link
 * com.lantz.airouter.memory.ChatMemoryConfig#coderMemoryProvider}.
 */
@AiService(
    wiringMode = AiServiceWiringMode.EXPLICIT,
    streamingChatModel = "coderStreamingModel",
    chatMemoryProvider = "coderMemoryProvider",
    // no tools here — tool use is handled upstream by the router
    contentRetriever = "coderRetriever")
@SystemMessage(
    """
        You are an expert Java developer. Write clean, well-structured code that follows
        SOLID principles and modern Java idioms (Java 21). Include brief inline comments
        only where the logic is non-obvious. If the user specifies a different language,
        follow its conventions instead.
        Never invent method signatures, library APIs, or class names that you are not certain \
        exist. If you are unsure whether an API or library feature exists, say so rather than \
        generating plausible-looking but fabricated code.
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
