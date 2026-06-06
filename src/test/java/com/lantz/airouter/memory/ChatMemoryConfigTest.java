package com.lantz.airouter.memory;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.*;
import dev.langchain4j.memory.chat.ChatMemoryProvider;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.memory.chat.TokenWindowChatMemory;
import dev.langchain4j.model.Tokenizer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.Constructor;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("ChatMemoryConfig")
class ChatMemoryConfigTest {

    private ChatMemoryConfig config;
    private SessionMemoryStore store;

    @BeforeEach
    void setUp() {
        config = new ChatMemoryConfig();
        ReflectionTestUtils.setField(config, "plannerTokenLimit", 6144);
        ReflectionTestUtils.setField(config, "coderTokenLimit", 6144);
        ReflectionTestUtils.setField(config, "defaultTokenLimit", 4096);
        store = new SessionMemoryStore(30);
    }

    @Test
    @DisplayName("plannerMemoryProvider creates a TokenWindowChatMemory per session")
    void plannerMemoryProvider() {
        ChatMemoryProvider provider = config.plannerMemoryProvider(store);
        assertNotNull(provider);
        assertInstanceOf(TokenWindowChatMemory.class, provider.get("session-1"));
    }

    @Test
    @DisplayName("coderMemoryProvider creates a TokenWindowChatMemory per session")
    void coderMemoryProvider() {
        ChatMemoryProvider provider = config.coderMemoryProvider(store);
        assertNotNull(provider);
        assertInstanceOf(TokenWindowChatMemory.class, provider.get("session-2"));
    }

    @Test
    @DisplayName("critic1MemoryProvider creates a TokenWindowChatMemory per session")
    void critic1MemoryProvider() {
        ChatMemoryProvider provider = config.critic1MemoryProvider(store);
        assertNotNull(provider);
        assertInstanceOf(TokenWindowChatMemory.class, provider.get("session-3"));
    }

    @Test
    @DisplayName("critic2MemoryProvider creates a TokenWindowChatMemory per session")
    void critic2MemoryProvider() {
        ChatMemoryProvider provider = config.critic2MemoryProvider(store);
        assertNotNull(provider);
        assertInstanceOf(TokenWindowChatMemory.class, provider.get("session-4"));
    }

    @Test
    @DisplayName("ragMemoryProvider creates a TokenWindowChatMemory per session")
    void ragMemoryProvider() {
        ChatMemoryProvider provider = config.ragMemoryProvider(store);
        assertNotNull(provider);
        assertInstanceOf(TokenWindowChatMemory.class, provider.get("session-5"));
    }

    @Test
    @DisplayName("fastMemoryProvider creates a MessageWindowChatMemory per session")
    void fastMemoryProvider() {
        ChatMemoryProvider provider = config.fastMemoryProvider(store);
        assertNotNull(provider);
        assertInstanceOf(MessageWindowChatMemory.class, provider.get("session-6"));
    }

    @Test
    @DisplayName("memory providers return independent memories per session id")
    void independentSessionMemories() {
        ChatMemoryProvider provider = config.plannerMemoryProvider(store);
        var mem1 = provider.get("session-a");
        var mem2 = provider.get("session-b");
        assertNotSame(mem1, mem2);
    }

    // ── SimpleTokenizer ──────────────────────────────────────────────────────

    private Tokenizer tokenizer() throws Exception {
        Class<?> cls = Class.forName("com.lantz.airouter.memory.ChatMemoryConfig$SimpleTokenizer");
        Constructor<?> ctor = cls.getDeclaredConstructor();
        ctor.setAccessible(true);
        return (Tokenizer) ctor.newInstance();
    }

    @Nested
    @DisplayName("SimpleTokenizer")
    class SimpleTokenizerTests {

        @Test
        @DisplayName("estimateTokenCountInText: null returns 0")
        void textNull() throws Exception {
            assertEquals(0, tokenizer().estimateTokenCountInText(null));
        }

        @Test
        @DisplayName("estimateTokenCountInText: short text returns at least 1")
        void textShort() throws Exception {
            assertEquals(1, tokenizer().estimateTokenCountInText("Hi"));
        }

        @Test
        @DisplayName("estimateTokenCountInText: 8-char text returns 2")
        void textEight() throws Exception {
            assertEquals(2, tokenizer().estimateTokenCountInText("12345678"));
        }

        @Test
        @DisplayName("estimateTokenCountInMessage: SystemMessage")
        void messageSystem() throws Exception {
            int count = tokenizer().estimateTokenCountInMessage(SystemMessage.from("1234"));
            assertEquals(1, count);
        }

        @Test
        @DisplayName("estimateTokenCountInMessage: UserMessage")
        void messageUser() throws Exception {
            int count = tokenizer().estimateTokenCountInMessage(UserMessage.from("12345678"));
            assertEquals(2, count);
        }

        @Test
        @DisplayName("estimateTokenCountInMessage: AiMessage with text")
        void messageAi() throws Exception {
            int count = tokenizer().estimateTokenCountInMessage(AiMessage.from("1234"));
            assertEquals(1, count);
        }

        @Test
        @DisplayName("estimateTokenCountInMessage: AiMessage with null text falls back to empty string (returns 1 minimum)")
        void messageAiNullText() throws Exception {
            AiMessage msg = AiMessage.from(List.of(
                    ToolExecutionRequest.builder().id("x").name("fn").arguments("{}").build()
            ));
            int count = tokenizer().estimateTokenCountInMessage(msg);
            assertEquals(1, count);
        }

        @Test
        @DisplayName("estimateTokenCountInMessage: ToolExecutionResultMessage")
        void messageToolResult() throws Exception {
            ToolExecutionResultMessage msg = ToolExecutionResultMessage.from(
                    ToolExecutionRequest.builder().id("y").name("fn").arguments("{}").build(),
                    "1234");
            int count = tokenizer().estimateTokenCountInMessage(msg);
            assertEquals(1, count);
        }

        @Test
        @DisplayName("estimateTokenCountInMessages: sums individual messages")
        void messages() throws Exception {
            List<ChatMessage> msgs = List.of(
                    SystemMessage.from("1234"),    // 1
                    UserMessage.from("12345678")   // 2
            );
            int count = tokenizer().estimateTokenCountInMessages(msgs);
            assertEquals(3, count);
        }

        @Test
        @DisplayName("estimateTokenCountInToolSpecifications: sums description lengths")
        void toolSpecs() throws Exception {
            ToolSpecification spec = ToolSpecification.builder()
                    .name("fn").description("12345678").build();
            int count = tokenizer().estimateTokenCountInToolSpecifications(List.of(spec));
            assertEquals(2, count);
        }

        @Test
        @DisplayName("estimateTokenCountInToolExecutionRequests: sums argument lengths")
        void toolRequests() throws Exception {
            ToolExecutionRequest req = ToolExecutionRequest.builder()
                    .id("z").name("fn").arguments("12345678").build();
            int count = tokenizer().estimateTokenCountInToolExecutionRequests(List.of(req));
            assertEquals(2, count);
        }
    }
}
