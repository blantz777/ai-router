package com.lantz.airouter.agents;

import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.SystemMessage;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.spring.AiService;
import dev.langchain4j.service.spring.AiServiceWiringMode;

@AiService(
        wiringMode = AiServiceWiringMode.EXPLICIT,
        chatModel = "plannerModel",
        chatMemoryProvider = "plannerMemoryProvider"
        // llama3:70b does not support the Ollama tools API — no tools here
)
@SystemMessage("""
        You are a senior software architect. Your role is to break complex tasks into a clear,
        numbered implementation plan before any code is written. Be thorough: identify subtasks,
        dependencies, risks, and the order of execution. Output only the plan — do not write code.
        """)
public interface PlannerAgent {
    String plan(@MemoryId String sessionId, @UserMessage String task);
}
