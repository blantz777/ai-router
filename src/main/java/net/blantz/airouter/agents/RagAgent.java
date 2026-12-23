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
 * LangChain4j AI service for document-grounded question answering (RAG).
 *
 * <p>Backed by the {@code role=fast} backend, the same model as {@link FastAgent} (see {@code
 * backends.properties} / {@code cluster.properties}), but with a dedicated memory provider and
 * content retriever.
 *
 * <p>The {@code ragRetriever} uses the broadest settings ({@code retriever.rag.*} in {@code
 * rag.properties}) so the model can synthesize answers from multiple document chunks. Qdrant is
 * queried via gRPC at {@code cluster.qdrant.host} / {@code cluster.qdrant.grpc-port}.
 *
 * <p>The system message restricts the model to the injected documents — it must not answer from
 * training knowledge — and asks for the answer stated plainly as fact, without a "Based on the
 * provided text…" opener, citations or quotes. It keeps the instruction to say so when the
 * documents lack the answer: tested 2026-10-30 on qwen3.5:4b, prompts that also forbade mentioning
 * the documents made it invent answers instead (IDIC → "Inertial Damping Inhibitor Constant").
 *
 * <p>The answer names its sources after it, from the retrieved chunks rather than the model
 * (Ai-router#23, {@link net.blantz.airouter.rag.RagSources}): {@link #answer} returns a {@link
 * Result} with them, and the route handler reads them from {@link TokenStream#onRetrieved} when
 * streaming. The model itself still doesn't cite.
 *
 * <p>Session memory is bounded by a {@code TokenWindowChatMemory} ({@code
 * memory.token-limit.default}) defined in {@link
 * net.blantz.airouter.memory.ChatMemoryConfig#ragMemoryProvider}.
 */
// Built by config.AgentBeans with AiServices.builder (Ai-router#34).
@SystemMessage(
    """
        Answer questions using only the documents provided to you. Do not use prior knowledge.
        Lead with the answer itself, stated plainly as fact. Do not open with a phrase like "Based
        on the provided text" or "According to the documents", and do not cite or quote the
        documents. If the answer is not in the provided documents, say so explicitly rather than
        guessing.
        """)
public interface RagAgent {
  /**
   * Answers a question using only the documents retrieved from Qdrant.
   *
   * @param sessionId LangChain4j memory key for conversation continuity
   * @param question user question to answer from the document store
   * @return the answer, or an explicit statement that it is not in the documents, with the
   *     retrieved contents ({@link Result#sources()})
   * @param params per-call parameters; {@code searchText} replaces the question as the
   *     knowledge-base query (see {@link net.blantz.airouter.classifier.FollowUp#SEARCH_TEXT})
   */
  Result<String> answer(
      @MemoryId String sessionId, @UserMessage String question, InvocationParameters params);

  /**
   * Streaming form of {@link #answer}: same retrieval, memory and instructions, with the answer
   * delivered as it is generated (via {@code fastStreamingModel}).
   *
   * @param sessionId LangChain4j memory key for conversation continuity
   * @param question user question to answer from the document store
   * @param params per-call parameters, as for {@link #answer}
   * @return a token stream of the answer; nothing runs until {@link TokenStream#start()}
   */
  TokenStream answerStream(
      @MemoryId String sessionId, @UserMessage String question, InvocationParameters params);
}
