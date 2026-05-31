package com.lantz.airouter.agents;

import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.SystemMessage;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.spring.AiService;
import dev.langchain4j.service.spring.AiServiceWiringMode;

@AiService(
        wiringMode = AiServiceWiringMode.EXPLICIT,
        chatModel = "coderModel",
        chatMemoryProvider = "coderMemoryProvider",
        contentRetriever = "coderRetriever"
        // qwen2.5-coder:32b does not support the Ollama tools API — no tools here
        // coderRetriever: minScore=0.75, maxResults=5 — highest threshold so only
        // precise code-context chunks are injected (near-misses produce wrong code)
)
@SystemMessage("""
        You are an expert Java developer. Write clean, well-structured code that follows
        SOLID principles and modern Java idioms (Java 21). Include brief inline comments
        only where the logic is non-obvious. If the user specifies a different language,
        follow its conventions instead.
        """)
public interface CoderAgent {
    String code(@MemoryId String sessionId, @UserMessage String specification);
}
