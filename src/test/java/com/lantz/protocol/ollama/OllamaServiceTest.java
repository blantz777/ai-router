package com.lantz.protocol.ollama;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lantz.mcpserver.config.McpToolProvider;
import com.lantz.protocol.interfaces.DispatchService;
import com.lantz.protocol.interfaces.LocalConfig;
import com.lantz.protocol.utils.FormatAdapter;
import com.lantz.protocol.utils.ProtocolUtils;
import com.lantz.protocol.utils.SessionIdExtractor;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@DisplayName("OllamaService")
class OllamaServiceTest {

    @Mock private DispatchService dispatch;
    @Mock private FormatAdapter adapter;
    @Mock private SessionIdExtractor sessionIdExtractor;
    @Mock private LocalConfig localConfig;
    @Mock private ProtocolUtils protocolUtils;
    @Mock private McpToolProvider mcpTools;
    @Mock private HttpServletResponse response;
    @Mock private HttpServletRequest request;

    private OllamaService service;
    private final ObjectMapper mapper = new ObjectMapper();

    @BeforeEach
    void setUp() {
        service = new OllamaService(dispatch, adapter, sessionIdExtractor,
                localConfig, protocolUtils, mcpTools);
    }

    @Nested
    @DisplayName("handleVersion")
    class HandleVersion {

        @Test
        @DisplayName("returns 200 with version field")
        void returnsVersion() {
            ResponseEntity<ObjectNode> result = service.handleVersion();
            assertAll(
                    () -> assertEquals(HttpStatus.OK, result.getStatusCode()),
                    () -> assertNotNull(result.getBody()),
                    () -> assertFalse(result.getBody().path("version").isMissingNode())
            );
        }
    }

    @Nested
    @DisplayName("handlePs")
    class HandlePs {

        @Test
        @DisplayName("returns 200 with empty models array")
        void returnsEmptyPs() {
            ResponseEntity<ObjectNode> result = service.handlePs();
            assertAll(
                    () -> assertEquals(HttpStatus.OK, result.getStatusCode()),
                    () -> assertNotNull(result.getBody()),
                    () -> assertTrue(result.getBody().path("models").isArray()),
                    () -> assertEquals(0, result.getBody().path("models").size())
            );
        }
    }

    @Nested
    @DisplayName("handleMe")
    class HandleMe {

        @Test
        @DisplayName("returns 200 with empty object")
        void returnsEmptyObject() {
            ResponseEntity<ObjectNode> result = service.handleMe();
            assertAll(
                    () -> assertEquals(HttpStatus.OK, result.getStatusCode()),
                    () -> assertNotNull(result.getBody()),
                    () -> assertEquals(0, result.getBody().size())
            );
        }
    }

    @Nested
    @DisplayName("handleShow")
    class HandleShow {

        @Test
        @DisplayName("returns 200 with model metadata structure")
        void returnsModelMetadata() throws Exception {
            ObjectNode body = mapper.createObjectNode();
            body.put("model", "auto");
            ResponseEntity<ObjectNode> result = service.handleShow(body);
            assertAll(
                    () -> assertEquals(HttpStatus.OK, result.getStatusCode()),
                    () -> assertNotNull(result.getBody()),
                    () -> assertFalse(result.getBody().path("details").isMissingNode()),
                    () -> assertFalse(result.getBody().path("modelfile").isMissingNode())
            );
        }
    }

    @Nested
    @DisplayName("handleModelTags")
    class HandleModelTags {

        @Test
        @DisplayName("returns 200 with models list from localConfig")
        void returnsModelTags() {
            when(localConfig.getModelsList()).thenReturn(new String[][]{
                    {"auto", "General purpose"},
                    {"coder", "Code specialist"}
            });
            ResponseEntity<ObjectNode> result = service.handleModelTags();
            assertAll(
                    () -> assertEquals(HttpStatus.OK, result.getStatusCode()),
                    () -> assertNotNull(result.getBody()),
                    () -> assertEquals(2, result.getBody().path("models").size()),
                    () -> assertEquals("auto", result.getBody().path("models").get(0).path("name").asText()),
                    () -> assertEquals(64, result.getBody().path("models").get(0).path("digest").asText().length())
            );
        }

        @Test
        @DisplayName("returns empty models list when no models configured")
        void emptyModelsList() {
            when(localConfig.getModelsList()).thenReturn(new String[][]{});
            ResponseEntity<ObjectNode> result = service.handleModelTags();
            assertEquals(0, result.getBody().path("models").size());
        }
    }

    // ── handleChat ───────────────────────────────────────────────────────────

    @Nested
    @DisplayName("handleChat")
    class HandleChat {

        @Test
        @DisplayName("non-streaming returns StreamingResponseBody that writes NDJSON done line")
        void nonStreamingWritesDone() throws Exception {
            ObjectNode body = mapper.createObjectNode();
            body.put("model", "auto");
            body.put("stream", false);

            when(adapter.extractPrompt(body, FormatAdapter.Format.OLLAMA)).thenReturn("hello");
            when(adapter.extractModel(body)).thenReturn("auto");
            when(adapter.extractConversationId(body)).thenReturn(null);
            when(sessionIdExtractor.extract(request, null, null)).thenReturn("sess1");
            when(mcpTools.findMcpTool("hello")).thenReturn(null);
            when(dispatch.dispatch("hello", "auto", "sess1")).thenReturn("hi there");

            Object result = service.handleChat(body, request, response);

            assertInstanceOf(StreamingResponseBody.class, result);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ((StreamingResponseBody) result).writeTo(out);
            String ndjson = out.toString(StandardCharsets.UTF_8);
            assertTrue(ndjson.contains("\"done\":true"));
            assertTrue(ndjson.contains("hi there"));
        }

        @Test
        @DisplayName("streaming (stream=true) invokes chunk handler and writes done line")
        void streamingWritesDone() throws Exception {
            ObjectNode body = mapper.createObjectNode();
            body.put("model", "auto");
            body.put("stream", true);

            when(adapter.extractPrompt(body, FormatAdapter.Format.OLLAMA)).thenReturn("stream me");
            when(adapter.extractModel(body)).thenReturn("auto");
            when(adapter.extractConversationId(body)).thenReturn(null);
            when(sessionIdExtractor.extract(request, null, null)).thenReturn("sess2");
            when(mcpTools.findMcpTool("stream me")).thenReturn(null);

            org.mockito.ArgumentCaptor<com.lantz.protocol.utils.ProtocolUtils.ChunkHandler> captor =
                    org.mockito.ArgumentCaptor.forClass(com.lantz.protocol.utils.ProtocolUtils.ChunkHandler.class);
            when(protocolUtils.ollamaStream(eq("stream me"), captor.capture())).thenAnswer(inv -> {
                captor.getValue().handle("hello", false);
                captor.getValue().handle("", false);
                return 5;
            });

            Object result = service.handleChat(body, request, response);

            assertInstanceOf(StreamingResponseBody.class, result);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ((StreamingResponseBody) result).writeTo(out);
            String ndjson = out.toString(StandardCharsets.UTF_8);
            assertTrue(ndjson.contains("\"done\":true"));
        }

        @Test
        @DisplayName("MCP tool match: calls dispatchToolCall and writes image URL")
        void mcpToolImageGeneration() throws Exception {
            ObjectNode body = mapper.createObjectNode();
            body.put("model", "auto");
            body.put("stream", false);

            when(adapter.extractPrompt(body, FormatAdapter.Format.OLLAMA)).thenReturn("generate an image of a cat");
            when(adapter.extractModel(body)).thenReturn("auto");
            when(adapter.extractConversationId(body)).thenReturn(null);
            when(sessionIdExtractor.extract(request, null, null)).thenReturn("sess3");
            when(mcpTools.findMcpTool("generate an image of a cat")).thenReturn("generate_image");
            when(protocolUtils.buildToolArguments(any(), any(), any(), any()))
                    .thenReturn(mapper.createObjectNode().put("prompt", "a cat"));

            ArrayNode toolResult = mapper.createArrayNode();
            toolResult.addObject().put("type", "text").put("text",
                    "Image generated successfully\nURL: http://localhost:8080/images/cat.png");
            when(mcpTools.dispatchToolCall(eq("generate_image"), any(), any())).thenReturn(toolResult);
            when(protocolUtils.extractTextFromToolResult(toolResult))
                    .thenReturn("Image generated successfully\nURL: http://localhost:8080/images/cat.png");

            Object result = service.handleChat(body, request, response);
            assertInstanceOf(StreamingResponseBody.class, result);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ((StreamingResponseBody) result).writeTo(out);
            String ndjson = out.toString(StandardCharsets.UTF_8);
            assertTrue(ndjson.contains("\"done\":true"));
        }

        @Test
        @DisplayName("MCP tool match: non-image result streams narration with chunk handler invoked")
        void mcpToolNonImageNarration() throws Exception {
            ObjectNode body = mapper.createObjectNode();
            body.put("model", "auto");
            body.put("stream", false);

            when(adapter.extractPrompt(body, FormatAdapter.Format.OLLAMA)).thenReturn("what is the weather in Tampa?");
            when(adapter.extractModel(body)).thenReturn("auto");
            when(adapter.extractConversationId(body)).thenReturn(null);
            when(sessionIdExtractor.extract(request, null, null)).thenReturn("sess4");
            when(mcpTools.findMcpTool("what is the weather in Tampa?")).thenReturn("get_weather_forecast");
            when(protocolUtils.buildToolArguments(any(), any(), any(), any()))
                    .thenReturn(mapper.createObjectNode().put("location", "Tampa"));

            ArrayNode toolResult = mapper.createArrayNode();
            toolResult.addObject().put("type", "text").put("text", "# Weather for Tampa\n72°F sunny");
            when(mcpTools.dispatchToolCall(eq("get_weather_forecast"), any(), any())).thenReturn(toolResult);
            when(protocolUtils.extractTextFromToolResult(toolResult)).thenReturn("# Weather for Tampa\n72°F sunny");

            org.mockito.ArgumentCaptor<com.lantz.protocol.utils.ProtocolUtils.ChunkHandler> captor =
                    org.mockito.ArgumentCaptor.forClass(com.lantz.protocol.utils.ProtocolUtils.ChunkHandler.class);
            when(protocolUtils.ollamaStream(any(), captor.capture())).thenAnswer(inv -> {
                captor.getValue().handle("72 and sunny", false);
                captor.getValue().handle("", false);
                return 10;
            });

            Object result = service.handleChat(body, request, response);
            assertInstanceOf(StreamingResponseBody.class, result);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ((StreamingResponseBody) result).writeTo(out);
            assertTrue(out.toString(StandardCharsets.UTF_8).contains("\"done\":true"));
        }
    }

    @Nested
    @DisplayName("handleGenerate")
    class HandleGenerate {

        @Test
        @DisplayName("dispatches and returns response when stream=false")
        void nonStreamingGenerate() throws Exception {
            ObjectNode body = mapper.createObjectNode();
            body.put("model", "auto");
            body.put("prompt", "write a haiku");
            body.put("stream", false);
            when(dispatch.dispatch(eq("write a haiku"), eq("auto"), anyString())).thenReturn("haiku response");

            Object result = service.handleGenerate(body, response);

            assertInstanceOf(ResponseEntity.class, result);
            @SuppressWarnings("unchecked")
            ResponseEntity<ObjectNode> entity = (ResponseEntity<ObjectNode>) result;
            assertAll(
                    () -> assertEquals(HttpStatus.OK, entity.getStatusCode()),
                    () -> assertEquals("haiku response", entity.getBody().path("response").asText()),
                    () -> assertTrue(entity.getBody().path("done").asBoolean())
            );
        }

        @Test
        @DisplayName("streaming path invokes chunk handler and writes NDJSON")
        void streamingGenerateWritesChunks() throws Exception {
            ObjectNode body = mapper.createObjectNode();
            body.put("model", "auto");
            body.put("prompt", "stream me");
            // No stream field — defaults to true

            org.mockito.ArgumentCaptor<com.lantz.protocol.utils.ProtocolUtils.ChunkHandler> captor =
                    org.mockito.ArgumentCaptor.forClass(com.lantz.protocol.utils.ProtocolUtils.ChunkHandler.class);
            when(protocolUtils.ollamaStream(eq("stream me"), captor.capture())).thenAnswer(inv -> {
                captor.getValue().handle("token1", false);
                captor.getValue().handle("", false);
                return 3;
            });

            Object result = service.handleGenerate(body, response);

            assertFalse(result instanceof ResponseEntity);
            assertInstanceOf(StreamingResponseBody.class, result);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ((StreamingResponseBody) result).writeTo(out);
            String ndjson = out.toString(StandardCharsets.UTF_8);
            assertTrue(ndjson.contains("\"done\":true"));
            assertTrue(ndjson.contains("token1"));
        }
    }
}
