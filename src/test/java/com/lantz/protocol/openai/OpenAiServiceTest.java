package com.lantz.protocol.openai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lantz.airouter.service.ClusterService;
import com.lantz.protocol.interfaces.LocalConfig;
import com.lantz.protocol.utils.FormatAdapter;
import com.lantz.protocol.utils.ProtocolUtils;
import com.lantz.protocol.utils.SessionIdExtractor;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@DisplayName("OpenAiService")
class OpenAiServiceTest {

    @Mock private ClusterService dispatch;
    @Mock private FormatAdapter adapter;
    @Mock private SessionIdExtractor sessionIdExtractor;
    @Mock private LocalConfig localConfig;
    @Mock private ProtocolUtils protocolUtils;
    @Mock private HttpServletRequest request;

    private OpenAiService service;
    private final ObjectMapper mapper = new ObjectMapper();

    @BeforeEach
    void setUp() {
        service = new OpenAiService(dispatch, protocolUtils, localConfig, adapter, sessionIdExtractor);
    }

    @Nested
    @DisplayName("handleListModels")
    class HandleListModels {

        @Test
        @DisplayName("returns 200 with models list from adapter")
        void returnsModelsList() {
            ObjectNode modelsResponse = mapper.createObjectNode();
            modelsResponse.put("object", "list");
            modelsResponse.putArray("data");
            when(adapter.buildModelsList()).thenReturn(modelsResponse);

            ResponseEntity<ObjectNode> result = service.handleListModels();

            assertAll(
                    () -> assertEquals(HttpStatus.OK, result.getStatusCode()),
                    () -> assertNotNull(result.getBody()),
                    () -> assertEquals("list", result.getBody().path("object").asText())
            );
        }
    }

    @Nested
    @DisplayName("handleChatCompletions non-streaming")
    class HandleChatCompletionsNonStreaming {

        @Test
        @DisplayName("dispatches and wraps response in OpenAI format when stream=false")
        void nonStreamingDispatch() {
            ObjectNode body = mapper.createObjectNode();
            body.put("stream", false);

            when(adapter.extractPrompt(body, FormatAdapter.Format.OPENAI)).thenReturn("hello");
            when(adapter.extractModel(body)).thenReturn("auto");
            when(adapter.extractConversationId(body)).thenReturn(null);
            when(request.getHeader("Authorization")).thenReturn(null);
            when(sessionIdExtractor.extract(request, null, null)).thenReturn("sess1");
            when(dispatch.resolveSpecialistCategory("auto")).thenReturn(null);
            when(dispatch.dispatch("hello", "auto", "sess1")).thenReturn("the response");

            ObjectNode wrapped = mapper.createObjectNode();
            wrapped.put("object", "chat.completion");
            when(adapter.wrapOpenAi("the response", "auto")).thenReturn(wrapped);

            Object result = service.handleChatCompletions(body, request);

            assertInstanceOf(ResponseEntity.class, result);
            @SuppressWarnings("unchecked")
            ResponseEntity<ObjectNode> entity = (ResponseEntity<ObjectNode>) result;
            assertEquals(HttpStatus.OK, entity.getStatusCode());
        }

        @Test
        @DisplayName("returns SseEmitter when stream=true with no specialist category")
        void streamingFastPath() {
            ObjectNode body = mapper.createObjectNode();
            body.put("stream", true);

            when(adapter.extractPrompt(body, FormatAdapter.Format.OPENAI)).thenReturn("hello");
            when(adapter.extractModel(body)).thenReturn("auto");
            when(adapter.extractConversationId(body)).thenReturn(null);
            when(request.getHeader("Authorization")).thenReturn(null);
            when(sessionIdExtractor.extract(request, null, null)).thenReturn(null);
            when(dispatch.resolveSpecialistCategory("auto")).thenReturn(null);

            Object result = service.handleChatCompletions(body, request);

            assertInstanceOf(SseEmitter.class, result);
        }

        @Test
        @DisplayName("returns SseEmitter when stream=true with specialist category")
        void streamingSpecialistPath() {
            ObjectNode body = mapper.createObjectNode();
            body.put("stream", true);

            when(adapter.extractPrompt(body, FormatAdapter.Format.OPENAI)).thenReturn("write code");
            when(adapter.extractModel(body)).thenReturn("coder");
            when(adapter.extractConversationId(body)).thenReturn(null);
            when(request.getHeader("Authorization")).thenReturn(null);
            when(sessionIdExtractor.extract(request, null, null)).thenReturn("sess2");
            when(dispatch.resolveSpecialistCategory("coder")).thenReturn("code");
            when(dispatch.routeByCategory(eq("code"), anyString(), eq("write code"))).thenReturn("code output");

            Object result = service.handleChatCompletions(body, request);

            assertInstanceOf(SseEmitter.class, result);
        }

        @Test
        @DisplayName("specialist SSE lambda executes writeOpenAiSse without error")
        void streamingSpecialistLambdaExecutes() throws Exception {
            ObjectNode body = mapper.createObjectNode();
            body.put("stream", true);

            when(adapter.extractPrompt(body, FormatAdapter.Format.OPENAI)).thenReturn("plan this");
            when(adapter.extractModel(body)).thenReturn("planner");
            when(adapter.extractConversationId(body)).thenReturn(null);
            when(request.getHeader("Authorization")).thenReturn(null);
            when(sessionIdExtractor.extract(request, null, null)).thenReturn("sess3");
            when(dispatch.resolveSpecialistCategory("planner")).thenReturn("plan");
            when(dispatch.routeByCategory(eq("plan"), anyString(), eq("plan this"))).thenReturn("the plan");
            when(localConfig.getDefaultModelTimeoutMs()).thenReturn(5000L);

            SseEmitter result = (SseEmitter) service.handleChatCompletions(body, request);

            java.util.concurrent.TimeUnit.MILLISECONDS.sleep(200);
            assertNotNull(result);
        }

        @Test
        @DisplayName("fast SSE lambda executes streamOllamaToOpenAiSse with chunk handler")
        void streamingFastLambdaExecutes() throws Exception {
            ObjectNode body = mapper.createObjectNode();
            body.put("stream", true);

            when(adapter.extractPrompt(body, FormatAdapter.Format.OPENAI)).thenReturn("hello");
            when(adapter.extractModel(body)).thenReturn("auto");
            when(adapter.extractConversationId(body)).thenReturn(null);
            when(request.getHeader("Authorization")).thenReturn(null);
            when(sessionIdExtractor.extract(request, null, null)).thenReturn(null);
            when(dispatch.resolveSpecialistCategory("auto")).thenReturn(null);
            when(localConfig.getDefaultModelTimeoutMs()).thenReturn(5000L);
            // model="auto" is non-blank so display() returns "auto" without calling getDefaultModelName()

            org.mockito.ArgumentCaptor<com.lantz.protocol.utils.ProtocolUtils.ChunkHandler> captor =
                    org.mockito.ArgumentCaptor.forClass(com.lantz.protocol.utils.ProtocolUtils.ChunkHandler.class);
            when(protocolUtils.ollamaStream(eq("hello"), captor.capture())).thenAnswer(inv -> {
                captor.getValue().handle("token", false);
                captor.getValue().handle("", false);
                captor.getValue().handle("", true);  // done=true branch
                return 2;
            });

            SseEmitter result = (SseEmitter) service.handleChatCompletions(body, request);

            verify(protocolUtils, timeout(1000)).ollamaStream(eq("hello"), any());
            assertNotNull(result);
        }
    }

    // ── display() and sid() null branches ─────────────────────────────────────

    @Nested
    @DisplayName("display and sid private helpers")
    class DisplayAndSid {

        @Test
        @DisplayName("display(null) falls back to localConfig.getDefaultModelName()")
        void displayNullFallsBack() throws Exception {
            when(localConfig.getDefaultModelName()).thenReturn("qwen2.5:7b");
            java.lang.reflect.Method m = OpenAiService.class
                    .getDeclaredMethod("display", String.class);
            m.setAccessible(true);
            String result = (String) m.invoke(service, (Object) null);
            assertEquals("qwen2.5:7b", result);
        }

        @Test
        @DisplayName("display(blank) falls back to localConfig.getDefaultModelName()")
        void displayBlankFallsBack() throws Exception {
            when(localConfig.getDefaultModelName()).thenReturn("qwen2.5:7b");
            java.lang.reflect.Method m = OpenAiService.class
                    .getDeclaredMethod("display", String.class);
            m.setAccessible(true);
            String result = (String) m.invoke(service, "  ");
            assertEquals("qwen2.5:7b", result);
        }

        @Test
        @DisplayName("sid(null) returns a random UUID string")
        void sidNullReturnsUuid() throws Exception {
            java.lang.reflect.Method m = OpenAiService.class
                    .getDeclaredMethod("sid", String.class);
            m.setAccessible(true);
            String result = (String) m.invoke(null, (Object) null);
            assertNotNull(result);
            assertFalse(result.isBlank());
        }
    }
}
