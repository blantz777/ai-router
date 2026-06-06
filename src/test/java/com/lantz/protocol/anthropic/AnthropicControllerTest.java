package com.lantz.protocol.anthropic;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.ResponseEntity;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@DisplayName("AnthropicController")
class AnthropicControllerTest {

    @Mock private AnthropicService service;
    @Mock private HttpServletRequest request;
    private AnthropicController controller;
    private final ObjectMapper mapper = new ObjectMapper();

    @BeforeEach
    void setUp() {
        controller = new AnthropicController(service);
    }

    @Test
    @DisplayName("POST /v1/messages delegates to AnthropicService")
    void messagesDelegate() {
        ObjectNode body = mapper.createObjectNode().put("stream", false);
        ObjectNode response = mapper.createObjectNode().put("type", "message");
        ResponseEntity<ObjectNode> entity = ResponseEntity.ok(response);
        when(service.handleMessages(body, request)).thenReturn(entity);

        Object result = controller.messages(body, request);

        assertSame(entity, result);
        verify(service).handleMessages(body, request);
    }
}
