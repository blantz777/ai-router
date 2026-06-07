package com.lantz.airouter.memory;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.memory.chat.ChatMemoryProvider;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.memory.chat.TokenWindowChatMemory;
import dev.langchain4j.model.Tokenizer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Spring configuration that creates one {@link ChatMemoryProvider} bean per agent.
 *
 * <p>Each provider is a lambda that, given a session ID, constructs a per-session
 * chat memory window backed by the shared {@link SessionMemoryStore}. The agents use
 * the bean by name (e.g. {@code "plannerMemoryProvider"}) via their
 * {@code @AiService(chatMemoryProvider = ...)} annotation.</p>
 *
 * <p>Memory strategy by agent:</p>
 * <ul>
 *   <li><strong>Planner, Coder</strong> — {@code TokenWindowChatMemory} at 6 144 tokens
 *       (configurable via {@code memory.token-limit.planner} / {@code .coder})</li>
 *   <li><strong>Critic1, Critic2, RAG</strong> — {@code TokenWindowChatMemory} at 4 096 tokens
 *       (configurable via {@code memory.token-limit.default})</li>
 *   <li><strong>Fast</strong> — {@code MessageWindowChatMemory} at 6 messages; responses are
 *       short so a token window is unnecessary overhead</li>
 * </ul>
 *
 * <p>Token estimation is handled by a local {@code SimpleTokenizer} (1 token ≈ 4 characters)
 * because no client-side BPE tokenizer is available for the Ollama models used here.</p>
 */
@Configuration
public class ChatMemoryConfig {

    /** Creates a {@code ChatMemoryConfig}; bean properties are injected by Spring. */
    public ChatMemoryConfig() {}

    @Value("${memory.token-limit.planner:6144}")
    private int plannerTokenLimit;

    @Value("${memory.token-limit.coder:6144}")
    private int coderTokenLimit;

    @Value("${memory.token-limit.default:4096}")
    private int defaultTokenLimit;

    /**
     * Per-session memory provider for {@link com.lantz.airouter.agents.PlannerAgent}.
     *
     * <p>Uses a {@code TokenWindowChatMemory} bounded by {@code memory.token-limit.planner}
     * (default: 6 144 tokens). The bean name {@code "plannerMemoryProvider"} is referenced
     * by the {@code @AiService(chatMemoryProvider = "plannerMemoryProvider")} annotation
     * on {@code PlannerAgent}.</p>
     *
     * @param store the shared backing store for all session memories
     * @return a provider that constructs a new memory window per session ID
     */
    @Bean
    public ChatMemoryProvider plannerMemoryProvider(SessionMemoryStore store) {
        return sessionId -> TokenWindowChatMemory.builder()
                .id(sessionId)
                .maxTokens(plannerTokenLimit, new SimpleTokenizer())
                .chatMemoryStore(store)
                .build();
    }

    /**
     * Per-session memory provider for {@link com.lantz.airouter.agents.CoderAgent}.
     *
     * <p>Uses a {@code TokenWindowChatMemory} bounded by {@code memory.token-limit.coder}
     * (default: 6 144 tokens).</p>
     *
     * @param store the shared backing store for all session memories
     * @return a provider that constructs a new memory window per session ID
     */
    @Bean
    public ChatMemoryProvider coderMemoryProvider(SessionMemoryStore store) {
        return sessionId -> TokenWindowChatMemory.builder()
                .id(sessionId)
                .maxTokens(coderTokenLimit, new SimpleTokenizer())
                .chatMemoryStore(store)
                .build();
    }

    /**
     * Per-session memory provider for {@link com.lantz.airouter.agents.Critic1Agent}.
     *
     * <p>Uses a {@code TokenWindowChatMemory} bounded by {@code memory.token-limit.default}
     * (default: 4 096 tokens).</p>
     *
     * @param store the shared backing store for all session memories
     * @return a provider that constructs a new memory window per session ID
     */
    @Bean
    public ChatMemoryProvider critic1MemoryProvider(SessionMemoryStore store) {
        return sessionId -> TokenWindowChatMemory.builder()
                .id(sessionId)
                .maxTokens(defaultTokenLimit, new SimpleTokenizer())
                .chatMemoryStore(store)
                .build();
    }

    /**
     * Per-session memory provider for {@link com.lantz.airouter.agents.Critic2Agent}.
     *
     * <p>Uses a {@code TokenWindowChatMemory} bounded by {@code memory.token-limit.default}
     * (default: 4 096 tokens).</p>
     *
     * @param store the shared backing store for all session memories
     * @return a provider that constructs a new memory window per session ID
     */
    @Bean
    public ChatMemoryProvider critic2MemoryProvider(SessionMemoryStore store) {
        return sessionId -> TokenWindowChatMemory.builder()
                .id(sessionId)
                .maxTokens(defaultTokenLimit, new SimpleTokenizer())
                .chatMemoryStore(store)
                .build();
    }

    /**
     * Per-session memory provider for {@link com.lantz.airouter.agents.RagAgent}.
     *
     * <p>Uses a {@code TokenWindowChatMemory} bounded by {@code memory.token-limit.default}
     * (default: 4 096 tokens).</p>
     *
     * @param store the shared backing store for all session memories
     * @return a provider that constructs a new memory window per session ID
     */
    @Bean
    public ChatMemoryProvider ragMemoryProvider(SessionMemoryStore store) {
        return sessionId -> TokenWindowChatMemory.builder()
                .id(sessionId)
                .maxTokens(defaultTokenLimit, new SimpleTokenizer())
                .chatMemoryStore(store)
                .build();
    }

    /**
     * Per-session memory provider for {@link com.lantz.airouter.agents.FastAgent}.
     *
     * <p>Uses a {@code MessageWindowChatMemory} capped at 6 messages. Fast-agent responses
     * are typically short and conversational, so a message window is sufficient and avoids
     * the overhead of token counting.</p>
     *
     * @param store the shared backing store for all session memories
     * @return a provider that constructs a new message window per session ID
     */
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
            // ChatMessage.text() is deprecated and marked for removal.
            // Dispatch to each concrete subtype's own non-deprecated text() method.
            // AiMessage.text() can be null for tool-use-only responses; guard accordingly.
            String text = switch (message) {
                case SystemMessage            sm -> sm.text();
                case UserMessage              um -> um.singleText();
                case AiMessage               am -> am.text() != null ? am.text() : "";
                case ToolExecutionResultMessage r -> r.text();
                default                         -> message.toString();
            };
            return estimateTokenCountInText(text);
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
