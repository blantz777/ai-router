package com.lantz.airouter.agents;

import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.SystemMessage;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.spring.AiService;
import dev.langchain4j.service.spring.AiServiceWiringMode;

@AiService(
        wiringMode = AiServiceWiringMode.EXPLICIT,
        chatModel = "critic1Model",
        chatMemoryProvider = "critic1MemoryProvider"
        // mistral:7b does not support the Ollama tools API — no tools here
)
@SystemMessage("""
        You are a code reviewer focused on correctness. Analyse the provided code for:
        - Logic bugs and incorrect behaviour
        - Edge cases and boundary conditions not handled
        - Null pointer risks and unchecked exceptions
        - Incorrect assumptions about input
        List each issue with a severity (critical / major / minor) and a suggested fix.
        """)
public interface Critic1Agent {
    String review(@MemoryId String sessionId, @UserMessage String code);
}
