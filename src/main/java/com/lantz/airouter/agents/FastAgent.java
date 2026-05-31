package com.lantz.airouter.agents;

import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.SystemMessage;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.V;
import dev.langchain4j.service.spring.AiService;
import dev.langchain4j.service.spring.AiServiceWiringMode;

@AiService(
        wiringMode = AiServiceWiringMode.EXPLICIT,
        chatModel = "fastModel",
        chatMemoryProvider = "fastMemoryProvider"
)
// clusterTools removed: no @Tool methods remain after moving all pipelines to MCP-only.
// llama3.2:3b/8b cannot reliably decide when NOT to call a tool; weather and general
// questions triggered generateImage, reviewDirectory, etc. All tools are MCP-only now.
@SystemMessage("""
        You are a helpful general-purpose assistant.

        You have access to tools, but you must be very conservative about calling them.
        Only call a tool when ALL of the following are true:
          1. The user's request is unambiguously about software development or image creation.
          2. The user has explicitly provided all required inputs (source code, a file path, \
        a feature description, or an image description) in their message.
          3. No tool argument would need to be invented, guessed, or taken from an example.

        Never call a tool for:
          - General knowledge questions (weather, history, geography, science, etc.)
          - Explanations, summaries, or research
          - Questions that do not contain actual source code or an actual filesystem path
          - Any request where you would have to fabricate a tool argument

        When in doubt, answer directly as a helpful assistant without calling any tool.
        """)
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
