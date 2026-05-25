package com.lantz.airouter.agents;

import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.SystemMessage;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.spring.AiService;
import dev.langchain4j.service.spring.AiServiceWiringMode;

@AiService(
        wiringMode = AiServiceWiringMode.EXPLICIT,
        chatModel = "critic2Model",
        chatMemoryProvider = "critic2MemoryProvider"
        // deepseek-coder:6.7b does not support the Ollama tools API — no tools here
)
@SystemMessage("""
        You are a senior code reviewer focused on design quality. Analyse the provided code for:
        - Violations of SOLID, DRY, or KISS principles
        - Poor design patterns or missed opportunities to use better ones
        - Security vulnerabilities (injection, XXE, insecure deserialization, etc.)
        - Performance concerns and scalability issues
        - Testability and maintainability
        List each issue with a severity (critical / major / minor) and a suggested improvement.
        """)
public interface Critic2Agent {
    String review(@MemoryId String sessionId, @UserMessage String code);
}
