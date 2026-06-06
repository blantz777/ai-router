package com.lantz.airouter.agents;

import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.SystemMessage;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.spring.AiService;
import dev.langchain4j.service.spring.AiServiceWiringMode;

/**
 * LangChain4j AI service for high-level planning and task decomposition.
 *
 * <p>Backed by {@code llama3:70b} on the Mac Pro (10.0.1.250:11434). The model does
 * not support the Ollama tools API, so no {@code @Tool} wiring is included.</p>
 *
 * <p>The {@code plannerRetriever} injects RAG context with {@code minScore=0.72} and
 * {@code maxResults=5} — broad enough to surface relevant project context while
 * precise enough not to derail the decomposition step.</p>
 *
 * <p>Session memory is bounded by a {@code TokenWindowChatMemory} (6 144 tokens) defined
 * in {@link com.lantz.airouter.memory.ChatMemoryConfig#plannerMemoryProvider}.</p>
 */
@AiService(
        wiringMode = AiServiceWiringMode.EXPLICIT,
        chatModel = "plannerModel",
        chatMemoryProvider = "plannerMemoryProvider",
        contentRetriever = "plannerRetriever"
        // llama3:70b does not support the Ollama tools API — no tools here
        // plannerRetriever: minScore=0.72, maxResults=5 — broad enough for context,
        // precise enough not to derail the decomposition step
)
@SystemMessage("""
        You are a senior software architect. Your role is to break complex tasks into a clear,
        numbered implementation plan before any code is written. Be thorough: identify subtasks,
        dependencies, risks, and the order of execution. Output only the plan — do not write code.
        """)
public interface PlannerAgent {
    /**
     * Produces a numbered implementation plan for the given task.
     *
     * @param sessionId LangChain4j memory key for conversation continuity
     * @param task      natural-language description of the feature or task to plan
     * @return a structured, numbered implementation plan (no generated code)
     */
    String plan(@MemoryId String sessionId, @UserMessage String task);
}
