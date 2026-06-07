package com.lantz.protocol.gemini;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.ResponseEntity;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@DisplayName("GeminiController")
class GeminiControllerTest {

    @Mock private GeminiService service;
    @Mock private HttpServletRequest request;
    private GeminiController controller;

    @BeforeEach
    void setUp() {
        controller = new GeminiController(service, new ObjectMapper());
    }

    private GeminiRequest buildRequest() {
        return new GeminiRequest(List.of(
                new GeminiRequest.GeminiContent("user", List.of(
                        new GeminiRequest.GeminiContent.Part("hello")
                ))
        ), null, null);
    }

    @Test
    @DisplayName("POST generateContent delegates to GeminiService")
    void generateDelegate() {
        GeminiRequest body = buildRequest();
        GeminiResponse expected = GeminiResponse.of("hi");
        when(service.generate("gemini-pro", body, request)).thenReturn(expected);

        GeminiResponse result = controller.generate("gemini-pro", body, request);

        assertSame(expected, result);
        verify(service).generate("gemini-pro", body, request);
    }

    @Test
    @DisplayName("POST streamGenerateContent returns SSE-wrapped JSON")
    void streamDelegate() throws Exception {
        GeminiRequest body = buildRequest();
        GeminiResponse expected = GeminiResponse.of("streamed");
        when(service.generate("gemini-pro", body, request)).thenReturn(expected);

        ResponseEntity<String> result = controller.stream("gemini-pro", body, request);

        verify(service).generate("gemini-pro", body, request);
        assertAll(
            () -> assertEquals(200, result.getStatusCode().value()),
            () -> assertTrue(result.getBody().startsWith("data: ")),
            () -> assertTrue(result.getBody().endsWith("\n\n")),
            () -> assertTrue(result.getBody().contains("streamed"))
        );
    }
}
