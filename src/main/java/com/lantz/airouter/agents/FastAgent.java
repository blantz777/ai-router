package com.lantz.airouter.agents;

import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.V;
import dev.langchain4j.service.spring.AiService;
import dev.langchain4j.service.spring.AiServiceWiringMode;

@AiService(
        wiringMode = AiServiceWiringMode.EXPLICIT,
        chatModel = "fastModel",
        chatMemoryProvider = "fastMemoryProvider",
        tools = {"clusterTools"}
)
public interface FastAgent {

    String chat(@MemoryId String sessionId, @UserMessage String prompt);

    /**
     * Classify the prompt into one of five routing categories.
     * Returns exactly one word: code | plan | review | rag | fast
     *
     * Uses a method-level @UserMessage template so the full classification
     * instruction is baked in. The parameter uses @V (not @UserMessage) to
     * bind the prompt into the {{prompt}} placeholder without conflicting with
     * the method-level annotation.
     */
    @UserMessage("""
            Classify the following prompt into exactly one category. Reply with only the category word.

            Categories:
            - code  : programming, debugging, refactoring, code generation (source code tasks)
            - plan  : planning, design, architecture, breaking down a software task into steps
            - review: code review, critique, checking, verifying existing code
            - rag   : document search, "what does X say", "according to", knowledge base questions
            - fast  : everything else — general chat, image generation, creative requests,
                      drawing, painting, visualisation, pictures, illustrations, quick lookups

            Important: image generation ("generate an image", "draw", "create a picture", "make a
            photo of") is ALWAYS fast — never code or plan.

            Prompt: {{prompt}}

            Reply with one word only.
            """)
    String classify(@V("prompt") String prompt);
}
