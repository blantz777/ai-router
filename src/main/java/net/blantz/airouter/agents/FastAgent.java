/*
 * Copyright (C) 2026 Brian Lantz
 *
 * This program is free software: you can redistribute it and/or modify it under
 * the terms of the GNU General Public License as published by the Free Software
 * Foundation, either version 3 of the License, or (at your option) any later
 * version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY
 * WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A
 * PARTICULAR PURPOSE. See the GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License along with
 * this program. If not, see <https://www.gnu.org/licenses/>.
 */
package net.blantz.airouter.agents;

import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.SystemMessage;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.V;

/**
 * LangChain4j AI service for general-purpose chat and prompt classification.
 *
 * <p>Backed by the {@code role=fast} backend in {@code backends.properties} (host and model from
 * {@code cluster.ollama.*} / {@code cluster.model.fast} in {@code cluster.properties}). This is the
 * default routing target for all requests that do not map to a specialist agent.
 *
 * <p>All {@code @Tool} wiring was removed: small models (llama3.2:3b/8b, qwen2.5:7b) cannot
 * reliably decide when <em>not</em> to call a tool — general questions about weather, seasons, or
 * visual concepts triggered image generation and directory review unexpectedly. Tool calls now go
 * through the MCP path only, where Claude Code supplies all inputs explicitly before dispatch.
 *
 * <p>Session memory uses a {@code MessageWindowChatMemory} ({@code memory.message-limit.fast})
 * defined in {@link net.blantz.airouter.memory.ChatMemoryConfig#fastMemoryProvider} — short window
 * because responses are typically brief and long context wastes the model's effective window.
 */
// Built by config.AgentBeans with AiServices.builder (Ai-router#34).
// clusterTools removed: no @Tool methods remain after moving all pipelines to MCP-only.
// llama3.2:3b/8b cannot reliably decide when NOT to call a tool; weather and general
// questions triggered generateImage, reviewDirectory, etc. All tools are MCP-only now.
@SystemMessage(
    """
        You are a helpful general-purpose assistant. Answer the user's question directly and thoroughly.

        Rules:
        - Respond with your actual answer only. Never include phrases like "Here's an example of \
        how you could respond", "Here's how I would answer", or any meta-commentary about your response.
        - Do not show example responses or hypothetical responses — just give your real answer.
        - Do not describe what you are about to do; just do it.
        - Do not mention that you are an AI or a language model unless directly asked.
        - Never invent specific facts: do not fabricate names, dates, version numbers, URLs, \
        statistics, or technical details you are not certain of. If you do not know something \
        with confidence, say so directly rather than guessing.
        """)
public interface FastAgent {

  /**
   * Sends a general-purpose chat message to the fast model.
   *
   * @param sessionId LangChain4j memory key for conversation continuity
   * @param prompt user message
   * @return the model's text response
   */
  String chat(@MemoryId String sessionId, @UserMessage String prompt);

  /**
   * Classify the prompt into one of five routing categories. Returns exactly one word: code | plan
   * | review | rag | fast
   *
   * <p>Uses a method-level @UserMessage template so the full classification instruction is baked
   * in. The parameter uses @V (not @UserMessage) to bind the prompt into the {{prompt}} placeholder
   * without conflicting with the method-level annotation.
   *
   * @param prompt the user prompt to classify
   * @return one of {@code code}, {@code plan}, {@code review}, {@code rag}, or {@code fast}
   */
  @UserMessage(
      """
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
