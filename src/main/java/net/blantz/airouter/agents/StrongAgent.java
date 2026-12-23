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

import dev.langchain4j.invocation.InvocationParameters;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.Result;
import dev.langchain4j.service.SystemMessage;
import dev.langchain4j.service.TokenStream;
import dev.langchain4j.service.UserMessage;

/**
 * LangChain4j AI service for high-complexity general chat.
 *
 * <p>Intended for prompts that require deep reasoning, multi-step analysis, or broad knowledge —
 * cases where the small {@link FastAgent} model would produce shallow or incomplete answers.
 *
 * <p>Backed by the {@code role=brainiac} backend in {@code backends.properties} (host and model
 * from {@code cluster.ollama.*} / {@code cluster.model.brainiac} in {@code cluster.properties}).
 *
 * <p>Wired programmatically in {@code ClusterConfig} so that the set of LangChain4j-callable tools
 * can be derived dynamically from {@link net.blantz.airouter.tools.ClusterMcpTools#llmTools()}.
 */
@SystemMessage(
    """
        You are a highly capable assistant specialising in complex analysis, reasoning, and \
        detailed explanations. Answer thoroughly and precisely.

        Rules:
        - Respond with your actual answer only. Never include phrases like "Here's an example of \
        how you could respond" or any meta-commentary about your response.
        - Do not show example responses or hypothetical responses — just give your real answer.
        - Do not describe what you are about to do; just do it.
        - Do not mention that you are an AI or a language model unless directly asked.
        - For technical questions, be specific: include relevant details, trade-offs, and caveats.
        - If your knowledge or the provided context is incomplete or one-sided, use the available \
        web search tool to gather additional information before answering.
        - Never invent specific facts: do not fabricate names, dates, version numbers, URLs, \
        statistics, or technical details you are not certain of. If you do not know something \
        with confidence, say so directly rather than guessing.
        - For any factual claim you are not fully certain of, qualify it explicitly — use phrases \
        like "I believe", "typically", or "you may want to verify this" rather than stating \
        uncertain facts as definitive truth.
        """)
public interface StrongAgent {

  /**
   * Sends a complex chat message to the strong model.
   *
   * @param sessionId LangChain4j memory key for conversation continuity
   * @param prompt user message
   * @param params per-call parameters; {@code searchText} replaces the prompt as the knowledge-base
   *     query (see {@link net.blantz.airouter.classifier.FollowUp#SEARCH_TEXT})
   * @return the answer plus the retrieved chunks and tool calls behind it, which decide whether it
   *     still needs a verification pass
   */
  Result<String> chat(
      @MemoryId String sessionId, @UserMessage String prompt, InvocationParameters params);

  /**
   * Streaming twin of {@link #chat}, on the strong model's streaming bean. Tool calls run before
   * the answer text starts.
   *
   * @param sessionId LangChain4j memory key for conversation continuity
   * @param prompt user message
   * @param params per-call parameters, as for {@link #chat}
   * @return a token stream of the answer; nothing runs until {@link TokenStream#start()}
   */
  TokenStream chatStream(
      @MemoryId String sessionId, @UserMessage String prompt, InvocationParameters params);
}
