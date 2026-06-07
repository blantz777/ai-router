package com.lantz.protocol.gemini;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lantz.protocol.interfaces.DispatchService;
import com.lantz.protocol.utils.SessionIdExtractor;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@DisplayName("GeminiService")
class GeminiServiceTest {

    @Mock private DispatchService dispatch;
    @Mock private GeminiAdapter adapter;
    @Mock private SessionIdExtractor sessionIds;
    @Mock private HttpServletRequest httpRequest;

    private GeminiService service;

    @BeforeEach
    void setUp() {
        service = new GeminiService(dispatch, adapter, sessionIds, new ObjectMapper());
    }

    @Test
    @DisplayName("generate extracts session, converts prompt, dispatches, and wraps response")
    void generate() {
        GeminiRequest body = new GeminiRequest(List.of(
                new GeminiRequest.GeminiContent("user", List.of(
                        new GeminiRequest.GeminiContent.Part("write a poem")
                ))
        ), null, null);
        GeminiResponse expected = GeminiResponse.of("a lovely poem");

        when(sessionIds.extractGemini(httpRequest)).thenReturn("gemini:10.0.0.1");
        when(adapter.toPrompt(body)).thenReturn("write a poem");
        when(dispatch.dispatch("write a poem", "gemini-pro", "gemini:10.0.0.1")).thenReturn("a lovely poem");
        when(adapter.toResponse("a lovely poem")).thenReturn(expected);

        GeminiResponse result = service.generate("gemini-pro", body, httpRequest);

        assertSame(expected, result);
        verify(dispatch).dispatch("write a poem", "gemini-pro", "gemini:10.0.0.1");
    }

    @Test
    @DisplayName("generateSse returns SseEmitter immediately and completes asynchronously")
    void generateSse() throws Exception {
        GeminiRequest body = new GeminiRequest(List.of(
                new GeminiRequest.GeminiContent("user", List.of(
                        new GeminiRequest.GeminiContent.Part("hello")
                ))
        ), null, null);

        when(sessionIds.extractGemini(httpRequest)).thenReturn("gemini:10.0.0.1");
        when(adapter.toPrompt(body)).thenReturn("hello");
        when(dispatch.dispatch("hello", "gemini-pro", "gemini:10.0.0.1")).thenReturn("hi there");
        when(adapter.toResponse("hi there")).thenReturn(GeminiResponse.of("hi there"));

        CountDownLatch latch = new CountDownLatch(1);
        SseEmitter emitter = service.generateSse("gemini-pro", body, httpRequest);
        assertNotNull(emitter);

        emitter.onCompletion(latch::countDown);
        emitter.onError(t -> latch.countDown());

        assertTrue(latch.await(5, TimeUnit.SECONDS), "SseEmitter should complete within 5s");
        verify(dispatch).dispatch("hello", "gemini-pro", "gemini:10.0.0.1");
    }
}
