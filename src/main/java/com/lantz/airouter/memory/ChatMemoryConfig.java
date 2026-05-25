package com.lantz.airouter.memory;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.memory.chat.ChatMemoryProvider;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.memory.chat.TokenWindowChatMemory;
import dev.langchain4j.model.Tokenizer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class ChatMemoryConfig {

    @Value("${memory.token-limit.planner:6144}")
    private int plannerTokenLimit;

    @Value("${memory.token-limit.coder:6144}")
    private int coderTokenLimit;

    @Value("${memory.token-limit.default:4096}")
    private int defaultTokenLimit;

    /**
     * Per-session memory provider for the Planner agent (TokenWindow, 6144 tokens).
     * Bean name must match the @AiService memoryProviderName if specified; here we
     * rely on Spring's qualifier injection in ClusterAiServiceConfig.
     */
    @Bean
    public ChatMemoryProvider plannerMemoryProvider(SessionMemoryStore store) {
        return sessionId -> TokenWindowChatMemory.builder()
                .id(sessionId)
                .maxTokens(plannerTokenLimit, new SimpleTokenizer())
                .chatMemoryStore(store)
                .build();
    }

    @Bean
    public ChatMemoryProvider coderMemoryProvider(SessionMemoryStore store) {
        return sessionId -> TokenWindowChatMemory.builder()
                .id(sessionId)
                .maxTokens(coderTokenLimit, new SimpleTokenizer())
                .chatMemoryStore(store)
                .build();
    }

    @Bean
    public ChatMemoryProvider critic1MemoryProvider(SessionMemoryStore store) {
        return sessionId -> TokenWindowChatMemory.builder()
                .id(sessionId)
                .maxTokens(defaultTokenLimit, new SimpleTokenizer())
                .chatMemoryStore(store)
                .build();
    }

    @Bean
    public ChatMemoryProvider critic2MemoryProvider(SessionMemoryStore store) {
        return sessionId -> TokenWindowChatMemory.builder()
                .id(sessionId)
                .maxTokens(defaultTokenLimit, new SimpleTokenizer())
                .chatMemoryStore(store)
                .build();
    }

    @Bean
    public ChatMemoryProvider ragMemoryProvider(SessionMemoryStore store) {
        return sessionId -> TokenWindowChatMemory.builder()
                .id(sessionId)
                .maxTokens(defaultTokenLimit, new SimpleTokenizer())
                .chatMemoryStore(store)
                .build();
    }

    /** Fast agent uses a simple 6-message window — responses are short, no long context needed. */
    @Bean
    public ChatMemoryProvider fastMemoryProvider(SessionMemoryStore store) {
        return sessionId -> MessageWindowChatMemory.builder()
                .id(sessionId)
                .maxMessages(6)
                .chatMemoryStore(store)
                .build();
    }

    /**
     * Approximate tokenizer: 1 token ≈ 4 characters.
     * A proper BPE tokenizer is not available client-side for Ollama models;
     * this conservative estimate keeps us well within context limits.
     */
    private static class SimpleTokenizer implements Tokenizer {
        @Override
        public int estimateTokenCountInText(String text) {
            return text == null ? 0 : Math.max(1, text.length() / 4);
        }

        @Override
        public int estimateTokenCountInMessage(ChatMessage message) {
            return estimateTokenCountInText(message.text());
        }

        @Override
        public int estimateTokenCountInMessages(Iterable<ChatMessage> messages) {
            int total = 0;
            for (ChatMessage m : messages) total += estimateTokenCountInMessage(m);
            return total;
        }

        @Override
        public int estimateTokenCountInToolSpecifications(Iterable<ToolSpecification> specs) {
            int total = 0;
            for (ToolSpecification s : specs) total += estimateTokenCountInText(s.description());
            return total;
        }

        @Override
        public int estimateTokenCountInToolExecutionRequests(Iterable<ToolExecutionRequest> reqs) {
            int total = 0;
            for (ToolExecutionRequest r : reqs) total += estimateTokenCountInText(r.arguments());
            return total;
        }
    }
}
