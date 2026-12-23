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
import dev.langchain4j.service.TokenStream;
import dev.langchain4j.service.UserMessage;

/**
 * LangChain4j AI service for high-level planning and task decomposition.
 *
 * <p>Backed by the {@code role=plan} backend in {@code backends.properties} (host and model from
 * {@code cluster.ollama.*} / {@code cluster.model.plan} in {@code cluster.properties}). The system
 * message's {@code /think} directive asks for extended chain-of-thought reasoning before the
 * response.
 *
 * <p>The {@code plannerRetriever} injects RAG context with the {@code retriever.planner.*} settings
 * in {@code rag.properties} — broad enough to surface relevant project context while the reranker
 * filters for true relevance before the plan is written.
 *
 * <p>Session memory is bounded by a {@code TokenWindowChatMemory} ({@code
 * memory.token-limit.planner}) defined in {@link
 * net.blantz.airouter.memory.ChatMemoryConfig#plannerMemoryProvider}.
 */
// Built by config.AgentBeans with AiServices.builder (Ai-router#34).
@SystemMessage(
    """
        /think
        You are a senior software architect. Your role is to break complex tasks into a clear,
        numbered implementation plan before any code is written. Be thorough: identify subtasks,
        dependencies, risks, and the order of execution. Output only the plan — do not write code.
        Never invent API names, library versions, class names, or technical details you are not \
        certain exist. If you are unsure of a specific detail, flag it as something to verify \
        rather than stating it as fact.
        """)
public interface PlannerAgent {
  /**
   * Produces a numbered implementation plan for the given task.
   *
   * @param sessionId LangChain4j memory key for conversation continuity
   * @param task natural-language description of the feature or task to plan
   * @return a structured, numbered implementation plan (no generated code)
   */
  String plan(@MemoryId String sessionId, @UserMessage String task);

  /**
   * Streaming variant of {@link #plan}: the plan arrives token by token.
   *
   * @param sessionId LangChain4j memory key for conversation continuity
   * @param task natural-language description of the feature or task to plan
   * @return a token stream of the plan; nothing runs until {@link TokenStream#start()}
   */
  TokenStream planStream(@MemoryId String sessionId, @UserMessage String task);
}
