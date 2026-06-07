package com.lantz.protocol.openai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
@DisplayName("OpenAiController")
class OpenAiControllerTest {

    @Mock private OpenAiService service;
    @Mock private HttpServletRequest request;
    private OpenAiController controller;
    private final ObjectMapper mapper = new ObjectMapper();

    @BeforeEach
    void setUp() {
        controller = new OpenAiController(service);
    }

    @Test
    @DisplayName("POST /v1/chat/completions delegates to OpenAiService")
    void chatCompletionsDelegate() {
        ObjectNode body = mapper.createObjectNode();
        Object expected = ResponseEntity.ok(mapper.createObjectNode());
        when(service.handleChatCompletions(body, request)).thenReturn(expected);

        Object result = controller.chatCompletions(body, request);

        assertSame(expected, result);
        verify(service).handleChatCompletions(body, request);
    }

}
