package com.lantz.airouter.agents;

import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.SystemMessage;
import dev.langchain4j.service.TokenStream;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.spring.AiService;
import dev.langchain4j.service.spring.AiServiceWiringMode;

/**
 * LangChain4j AI service for document-grounded question answering (RAG).
 *
 * <p>Backed by {@code qwen3.5:4b} on the M1 Ultra 128GB (defiant.blantz.net:11434), the same model
 * as {@link FastAgent} but with a dedicated memory provider and content retriever.
 *
 * <p>The {@code ragRetriever} uses the broadest settings ({@code minScore=0.65}, {@code
 * maxResults=8}) so the model can synthezise answers from multiple document chunks. Qdrant is
 * queried via gRPC on port 6334 at {@code 10.0.0.254}.
 *
 * <p>The system message restricts the model to citing only injected documents — it must not answer
 * from training knowledge or hallucinate sources.
 *
 * <p>Session memory is bounded by a {@code TokenWindowChatMemory} (4 096 tokens) defined in {@link
 * com.lantz.airouter.memory.ChatMemoryConfig#ragMemoryProvider}.
 */
@AiService(
    wiringMode = AiServiceWiringMode.EXPLICIT,
    chatModel = "fastModel",
    streamingChatModel = "fastStreamingModel",
    chatMemoryProvider = "ragMemoryProvider",
    contentRetriever = "ragRetriever")
@SystemMessage(
    """
        Answer questions using only the documents provided to you. Do not use prior knowledge.
        Always cite the source document or section you are drawing from. If the answer is not
        in the provided documents, say so explicitly rather than guessing.
        """)
public interface RagAgent {
  /**
   * Answers a question using only the documents retrieved from Qdrant.
   *
   * @param sessionId LangChain4j memory key for conversation continuity
   * @param question user question to answer from the document store
   * @return an answer citing the relevant source documents, or an explicit statement that the
   *     answer is not present in the documents
   */
  String answer(@MemoryId String sessionId, @UserMessage String question);

  /**
   * Streaming form of {@link #answer}: same retrieval, memory and instructions, with the answer
   * delivered as it is generated (via {@code fastStreamingModel}).
   *
   * @param sessionId LangChain4j memory key for conversation continuity
   * @param question user question to answer from the document store
   * @return a token stream of the answer; nothing runs until {@link TokenStream#start()}
   */
  TokenStream answerStream(@MemoryId String sessionId, @UserMessage String question);
}
