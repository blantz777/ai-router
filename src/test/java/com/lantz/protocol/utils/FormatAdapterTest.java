package com.lantz.protocol.utils;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lantz.protocol.interfaces.LocalConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@DisplayName("FormatAdapter")
class FormatAdapterTest {

    @Mock
    private LocalConfig localConfig;

    private FormatAdapter adapter;
    private final ObjectMapper mapper = new ObjectMapper();

    @BeforeEach
    void setUp() {
        adapter = new FormatAdapter(localConfig);
        ReflectionTestUtils.setField(adapter, "serverName", "private-cluster");
    }

    // ── extractPrompt ─────────────────────────────────────────────────────────

    @Nested
    @DisplayName("extractPrompt")
    class ExtractPrompt {

        @Test
        @DisplayName("extracts last user text from OpenAI format")
        void openAiTextMessage() throws Exception {
            ObjectNode body = mapper.createObjectNode();
            ArrayNode messages = body.putArray("messages");
            addTextMessage(messages, "user", "hello from user");
            assertEquals("hello from user",
                    adapter.extractPrompt(body, FormatAdapter.Format.OPENAI));
        }

        @Test
        @DisplayName("extracts last user text from Ollama format")
        void ollamaTextMessage() throws Exception {
            ObjectNode body = mapper.createObjectNode();
            ArrayNode messages = body.putArray("messages");
            addTextMessage(messages, "user", "ollama prompt");
            assertEquals("ollama prompt",
                    adapter.extractPrompt(body, FormatAdapter.Format.OLLAMA));
        }

        @Test
        @DisplayName("extracts last user text from Anthropic format")
        void anthropicTextMessage() throws Exception {
            ObjectNode body = mapper.createObjectNode();
            ArrayNode messages = body.putArray("messages");
            addTextMessage(messages, "user", "anthropic prompt");
            assertEquals("anthropic prompt",
                    adapter.extractPrompt(body, FormatAdapter.Format.ANTHROPIC));
        }

        @Test
        @DisplayName("skips assistant messages and returns last user message")
        void skipsAssistantMessages() throws Exception {
            ObjectNode body = mapper.createObjectNode();
            ArrayNode messages = body.putArray("messages");
            addTextMessage(messages, "user", "first user");
            addTextMessage(messages, "assistant", "response");
            addTextMessage(messages, "user", "second user");
            assertEquals("second user",
                    adapter.extractPrompt(body, FormatAdapter.Format.OPENAI));
        }

        @Test
        @DisplayName("returns empty string when messages array is empty")
        void emptyMessages() throws Exception {
            ObjectNode body = mapper.createObjectNode();
            body.putArray("messages");
            assertEquals("", adapter.extractPrompt(body, FormatAdapter.Format.OPENAI));
        }

        @Test
        @DisplayName("extracts text from content-array Anthropic format")
        void anthropicContentArray() throws Exception {
            ObjectNode body = mapper.createObjectNode();
            ArrayNode messages = body.putArray("messages");
            ObjectNode msg = messages.addObject();
            msg.put("role", "user");
            ArrayNode content = msg.putArray("content");
            content.addObject().put("type", "text").put("text", "block one ");
            content.addObject().put("type", "text").put("text", "block two");
            assertEquals("block one block two",
                    adapter.extractPrompt(body, FormatAdapter.Format.ANTHROPIC));
        }

        @Test
        @DisplayName("skips non-text blocks in content array")
        void skipsNonTextBlocks() throws Exception {
            ObjectNode body = mapper.createObjectNode();
            ArrayNode messages = body.putArray("messages");
            ObjectNode msg = messages.addObject();
            msg.put("role", "user");
            ArrayNode content = msg.putArray("content");
            content.addObject().put("type", "image").put("source", "data");
            content.addObject().put("type", "text").put("text", "text only");
            assertEquals("text only",
                    adapter.extractPrompt(body, FormatAdapter.Format.OPENAI));
        }

        @Test
        @DisplayName("returns empty string when no user message exists")
        void noUserMessage() throws Exception {
            ObjectNode body = mapper.createObjectNode();
            ArrayNode messages = body.putArray("messages");
            addTextMessage(messages, "assistant", "assistant only");
            assertEquals("", adapter.extractPrompt(body, FormatAdapter.Format.OPENAI));
        }

        private void addTextMessage(ArrayNode messages, String role, String text) {
            messages.addObject().put("role", role).put("content", text);
        }
    }

    // ── extractConversationId ─────────────────────────────────────────────────

    @Nested
    @DisplayName("extractConversationId")
    class ExtractConversationId {

        @Test
        @DisplayName("returns id field value when present")
        void idPresent() throws Exception {
            ObjectNode body = mapper.createObjectNode();
            body.put("id", "conv-123");
            assertEquals("conv-123", adapter.extractConversationId(body));
        }

        @Test
        @DisplayName("returns null when id field is missing")
        void idMissing() throws Exception {
            ObjectNode body = mapper.createObjectNode();
            assertNull(adapter.extractConversationId(body));
        }
    }

    // ── extractModel ──────────────────────────────────────────────────────────

    @Nested
    @DisplayName("extractModel")
    class ExtractModel {

        @Test
        @DisplayName("returns model field value when present")
        void modelPresent() throws Exception {
            ObjectNode body = mapper.createObjectNode();
            body.put("model", "gpt-4");
            assertEquals("gpt-4", adapter.extractModel(body));
        }

        @Test
        @DisplayName("returns null when model field is missing")
        void modelMissing() throws Exception {
            ObjectNode body = mapper.createObjectNode();
            assertNull(adapter.extractModel(body));
        }
    }

    // ── wrapOpenAi ────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("wrapOpenAi")
    class WrapOpenAi {

        @Test
        @DisplayName("wraps response text in OpenAI format with given model")
        void withModel() {
            ObjectNode result = adapter.wrapOpenAi("hello", "gpt-4");
            assertAll(
                    () -> assertEquals("chat.completion", result.path("object").asText()),
                    () -> assertEquals("gpt-4", result.path("model").asText()),
                    () -> assertEquals("hello", result.path("choices").get(0).path("message").path("content").asText()),
                    () -> assertEquals("assistant", result.path("choices").get(0).path("message").path("role").asText()),
                    () -> assertEquals("stop", result.path("choices").get(0).path("finish_reason").asText())
            );
        }

        @Test
        @DisplayName("uses serverName when model is null")
        void nullModelUsesServerName() {
            ObjectNode result = adapter.wrapOpenAi("hi", null);
            assertEquals("private-cluster", result.path("model").asText());
        }

        @Test
        @DisplayName("id field starts with chatcmpl-")
        void idPrefix() {
            ObjectNode result = adapter.wrapOpenAi("x", "m");
            assertTrue(result.path("id").asText().startsWith("chatcmpl-"));
        }
    }

    // ── wrapAnthropic ─────────────────────────────────────────────────────────

    @Nested
    @DisplayName("wrapAnthropic")
    class WrapAnthropic {

        @Test
        @DisplayName("wraps response text in Anthropic format")
        void withModel() {
            ObjectNode result = adapter.wrapAnthropic("the response", "claude-3");
            assertAll(
                    () -> assertEquals("message", result.path("type").asText()),
                    () -> assertEquals("assistant", result.path("role").asText()),
                    () -> assertEquals("claude-3", result.path("model").asText()),
                    () -> assertEquals("end_turn", result.path("stop_reason").asText()),
                    () -> assertEquals("text", result.path("content").get(0).path("type").asText()),
                    () -> assertEquals("the response", result.path("content").get(0).path("text").asText())
            );
        }

        @Test
        @DisplayName("uses serverName when model is null")
        void nullModelUsesServerName() {
            ObjectNode result = adapter.wrapAnthropic("hi", null);
            assertEquals("private-cluster", result.path("model").asText());
        }

        @Test
        @DisplayName("id field starts with msg_")
        void idPrefix() {
            ObjectNode result = adapter.wrapAnthropic("x", "m");
            assertTrue(result.path("id").asText().startsWith("msg_"));
        }
    }

    // ── wrapOllama ────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("wrapOllama")
    class WrapOllama {

        @Test
        @DisplayName("wraps response text in Ollama format")
        void withModel() {
            ObjectNode result = adapter.wrapOllama("ollama reply", "qwen2.5:7b");
            assertAll(
                    () -> assertEquals("qwen2.5:7b", result.path("model").asText()),
                    () -> assertEquals("assistant", result.path("message").path("role").asText()),
                    () -> assertEquals("ollama reply", result.path("message").path("content").asText()),
                    () -> assertTrue(result.path("done").asBoolean()),
                    () -> assertEquals("stop", result.path("done_reason").asText())
            );
        }

        @Test
        @DisplayName("uses serverName when model is null")
        void nullModelUsesServerName() {
            ObjectNode result = adapter.wrapOllama("hi", null);
            assertEquals("private-cluster", result.path("model").asText());
        }
    }

    // ── buildModelsList ───────────────────────────────────────────────────────

    @Nested
    @DisplayName("buildModelsList")
    class BuildModelsList {

        @Test
        @DisplayName("returns list object with data array")
        void returnsList() {
            when(localConfig.getModelsList()).thenReturn(new String[][]{
                    {"auto", "General-purpose fast agent"},
                    {"coder", "Code specialist"}
            });
            ObjectNode result = adapter.buildModelsList();
            assertAll(
                    () -> assertEquals("list", result.path("object").asText()),
                    () -> assertEquals(2, result.path("data").size()),
                    () -> assertEquals("auto", result.path("data").get(0).path("id").asText()),
                    () -> assertEquals("coder", result.path("data").get(1).path("id").asText()),
                    () -> assertEquals("private-cluster", result.path("data").get(0).path("owned_by").asText())
            );
        }

        @Test
        @DisplayName("returns empty data array when models list is empty")
        void emptyModelsList() {
            when(localConfig.getModelsList()).thenReturn(new String[][]{});
            ObjectNode result = adapter.buildModelsList();
            assertEquals(0, result.path("data").size());
        }
    }
}
