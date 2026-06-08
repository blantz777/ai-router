package com.lantz.protocol.gemini;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lantz.protocol.interfaces.DispatchService;
import com.lantz.protocol.utils.SessionIdExtractor;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
@DisplayName("GeminiService")
class GeminiServiceTest {

  @Mock private DispatchService dispatch;
  @Mock private GeminiAdapter adapter;
  @Mock private SessionIdExtractor sessionIds;
  @Mock private HttpServletRequest httpRequest;
  @Mock private HttpServletResponse httpResponse;

  private GeminiService service;

  @BeforeEach
  void setUp() {
    service = new GeminiService(dispatch, adapter, sessionIds, new ObjectMapper());
  }

  @Test
  @DisplayName(
      "generate uses scorer session suffix to isolate complexity scorer from conversation memory")
  void generateUsesScorerSession() {
    GeminiRequest body =
        new GeminiRequest(
            List.of(
                new GeminiRequest.GeminiContent(
                    "user", List.of(new GeminiRequest.GeminiContent.Part("write a poem")))),
            null,
            null);
    GeminiResponse expected = GeminiResponse.of("a lovely poem");

    when(sessionIds.extractGemini(httpRequest)).thenReturn("gemini:10.0.0.1");
    when(adapter.toPrompt(body)).thenReturn("write a poem");
    when(dispatch.dispatch("write a poem", "gemini-pro", "gemini:10.0.0.1:scorer"))
        .thenReturn("a lovely poem");
    when(adapter.toResponse("a lovely poem")).thenReturn(expected);

    GeminiResponse result = service.generate("gemini-pro", body, httpRequest);

    assertAll(
        () -> assertSame(expected, result),
        () -> verify(dispatch).dispatch("write a poem", "gemini-pro", "gemini:10.0.0.1:scorer"));
  }

  @Test
  @DisplayName("generateSse writes SSE event directly to HttpServletResponse")
  void generateSseWritesToResponse() throws Exception {
    GeminiRequest body =
        new GeminiRequest(
            List.of(
                new GeminiRequest.GeminiContent(
                    "user", List.of(new GeminiRequest.GeminiContent.Part("hello")))),
            null,
            null);

    StringWriter captured = new StringWriter();
    when(sessionIds.extractGemini(httpRequest)).thenReturn("gemini:10.0.0.1");
    when(adapter.toPrompt(body, false)).thenReturn("hello");
    when(dispatch.dispatch("hello", "gemini-pro", "gemini:10.0.0.1")).thenReturn("hi there");
    when(adapter.toResponse("hi there")).thenReturn(GeminiResponse.of("hi there"));
    when(httpResponse.getWriter()).thenReturn(new PrintWriter(captured));

    service.generateSse("gemini-pro", body, httpRequest, httpResponse);

    String body2 = captured.toString();
    assertAll(
        () -> verify(httpResponse).setContentType("text/event-stream"),
        () -> verify(httpResponse).setCharacterEncoding("UTF-8"),
        () -> assertTrue(body2.startsWith("data: "), "SSE event must start with 'data: '"),
        () -> assertTrue(body2.endsWith("\n\n"), "SSE event must end with double newline"),
        () -> assertTrue(body2.contains("hi there"), "SSE event must contain reply text"));
  }
}
