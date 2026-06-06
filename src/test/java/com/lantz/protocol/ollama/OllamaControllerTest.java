package com.lantz.protocol.ollama;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@DisplayName("OllamaController")
class OllamaControllerTest {

    @Mock private OllamaService service;
    @Mock private HttpServletRequest request;
    @Mock private HttpServletResponse response;
    private OllamaController controller;
    private final ObjectMapper mapper = new ObjectMapper();

    @BeforeEach
    void setUp() {
        controller = new OllamaController(service);
    }

    @Test
    @DisplayName("HEAD / returns 200 OK")
    void healthHead() {
        ResponseEntity<Void> r = controller.healthHead();
        assertEquals(HttpStatus.OK, r.getStatusCode());
    }

    @Test
    @DisplayName("GET / returns 'Ollama is running'")
    void health() {
        ResponseEntity<String> r = controller.health();
        assertAll(
                () -> assertEquals(HttpStatus.OK, r.getStatusCode()),
                () -> assertEquals("Ollama is running", r.getBody())
        );
    }

    @Test
    @DisplayName("POST /api/chat delegates to OllamaService")
    void chat() {
        ObjectNode body = mapper.createObjectNode().put("model", "auto");
        Object expected = "streamed";
        when(service.handleChat(any(), any(), any())).thenReturn(expected);
        Object result = controller.chat(body, request, response);
        assertSame(expected, result);
        verify(service).handleChat(body, request, response);
    }

    @Test
    @DisplayName("POST /api/generate delegates to OllamaService")
    void generate() {
        ObjectNode body = mapper.createObjectNode().put("model", "auto");
        Object expected = "generated";
        when(service.handleGenerate(any(), any())).thenReturn(expected);
        Object result = controller.generate(body, response);
        assertSame(expected, result);
        verify(service).handleGenerate(body, response);
    }

    @Test
    @DisplayName("GET /api/tags delegates to OllamaService")
    void modelTags() {
        ObjectNode node = mapper.createObjectNode();
        when(service.handleModelTags()).thenReturn(ResponseEntity.ok(node));
        ResponseEntity<ObjectNode> result = controller.modelTags();
        assertSame(node, result.getBody());
        verify(service).handleModelTags();
    }

    @Test
    @DisplayName("GET /api/version delegates to OllamaService")
    void version() {
        ObjectNode node = mapper.createObjectNode().put("version", "0.0.1");
        when(service.handleVersion()).thenReturn(ResponseEntity.ok(node));
        ResponseEntity<ObjectNode> result = controller.version();
        assertSame(node, result.getBody());
        verify(service).handleVersion();
    }

    @Test
    @DisplayName("GET /api/ps delegates to OllamaService")
    void ps() {
        ObjectNode node = mapper.createObjectNode();
        when(service.handlePs()).thenReturn(ResponseEntity.ok(node));
        ResponseEntity<ObjectNode> result = controller.ps();
        assertSame(node, result.getBody());
        verify(service).handlePs();
    }

    @Test
    @DisplayName("POST /api/show delegates to OllamaService")
    void show() {
        ObjectNode body = mapper.createObjectNode().put("model", "auto");
        ObjectNode response = mapper.createObjectNode().put("modelfile", "");
        when(service.handleShow(any())).thenReturn(ResponseEntity.ok(response));
        ResponseEntity<ObjectNode> result = controller.show(body);
        assertSame(response, result.getBody());
        verify(service).handleShow(body);
    }

    @Test
    @DisplayName("POST /api/me delegates to OllamaService")
    void me() {
        ObjectNode node = mapper.createObjectNode();
        when(service.handleMe()).thenReturn(ResponseEntity.ok(node));
        ResponseEntity<ObjectNode> result = controller.me();
        assertSame(node, result.getBody());
        verify(service).handleMe();
    }
}
