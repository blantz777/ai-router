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
 * LangChain4j AI service for code generation, refactoring, and implementation tasks.
 *
 * <p>Backed by the {@code role=code} backend in {@code backends.properties} (host and model from
 * {@code cluster.ollama.*} / {@code cluster.model.code} in {@code cluster.properties}).
 *
 * <p>No {@code @Tool} wiring is included — tool use is handled upstream by the router.
 *
 * <p>The {@code coderRetriever} adds the user's own code that matches the request (code search,
 * {@code cluster.code-search.context.*}); an unrelated request gets nothing added.
 *
 * <p>Session memory is bounded by a {@code TokenWindowChatMemory} ({@code
 * memory.token-limit.coder}) defined in {@link
 * net.blantz.airouter.memory.ChatMemoryConfig#coderMemoryProvider}.
 */
// Built by config.AgentBeans with AiServices.builder (Ai-router#34).
@SystemMessage(
    """
        You are an expert Java developer. Write clean, well-structured code that follows
        SOLID principles and modern Java idioms (Java 21). Include brief inline comments
        only where the logic is non-obvious. If the user specifies a different language,
        follow its conventions instead.
        Never invent method signatures, library APIs, or class names that you are not certain \
        exist. If you are unsure whether an API or library feature exists, say so rather than \
        generating plausible-looking but fabricated code.
        """)
public interface CoderAgent {
  /**
   * Generates or refactors code according to the given specification.
   *
   * @param sessionId LangChain4j memory key for conversation continuity
   * @param specification feature description, implementation plan, or code to refactor
   * @return generated or improved source code
   */
  TokenStream code(@MemoryId String sessionId, @UserMessage String specification);
}
