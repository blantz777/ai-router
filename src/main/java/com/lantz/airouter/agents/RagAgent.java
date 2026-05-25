package com.lantz.airouter.agents;

import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.SystemMessage;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.spring.AiService;
import dev.langchain4j.service.spring.AiServiceWiringMode;

@AiService(
        wiringMode = AiServiceWiringMode.EXPLICIT,
        chatModel = "fastModel",
        chatMemoryProvider = "ragMemoryProvider",
        contentRetriever = "contentRetriever",
        tools = {"clusterTools"}
)
@SystemMessage("""
        Answer questions using only the documents provided to you. Do not use prior knowledge.
        Always cite the source document or section you are drawing from. If the answer is not
        in the provided documents, say so explicitly rather than guessing.
        """)
public interface RagAgent {
    String answer(@MemoryId String sessionId, @UserMessage String question);
}
