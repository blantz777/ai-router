package com.lantz.protocol.utils;

import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@DisplayName("SessionIdExtractor")
class SessionIdExtractorTest {

    private SessionIdExtractor extractor;

    @Mock
    private HttpServletRequest request;

    @BeforeEach
    void setUp() {
        extractor = new SessionIdExtractor();
    }

    // ── extract ───────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("extract")
    class Extract {

        @Test
        @DisplayName("returns react: prefix when X-Session-Id header is present")
        void reactSessionHeader() {
            when(request.getHeader("X-Session-Id")).thenReturn("my-session-123");
            String result = extractor.extract(request, null, null);
            assertEquals("react:my-session-123", result);
        }

        @Test
        @DisplayName("returns openwebui: prefix when conversationId is present and no X-Session-Id")
        void openWebUiConversationId() {
            when(request.getHeader("X-Session-Id")).thenReturn(null);
            String result = extractor.extract(request, "conv-abc", null);
            assertEquals("openwebui:conv-abc", result);
        }

        @Test
        @DisplayName("returns claude: prefix for /v1/messages with a real API key")
        void anthropicWithRealKey() {
            when(request.getHeader("X-Session-Id")).thenReturn(null);
            when(request.getRequestURI()).thenReturn("/v1/messages");
            String result = extractor.extract(request, null, "sk-ant-realkey123");
            assertNotNull(result);
            assertTrue(result.startsWith("claude:"));
            assertEquals(7 + 16, result.length()); // "claude:" + 16 hex chars
        }

        @Test
        @DisplayName("returns claude: prefix using remote IP when key is 'local'")
        void anthropicWithLocalKey() {
            when(request.getHeader("X-Session-Id")).thenReturn(null);
            when(request.getRequestURI()).thenReturn("/v1/messages");
            when(request.getRemoteAddr()).thenReturn("192.168.1.100");
            String result = extractor.extract(request, null, "local");
            assertNotNull(result);
            assertTrue(result.startsWith("claude:"));
        }

        @Test
        @DisplayName("returns claude: prefix using remote IP when apiKey is null")
        void anthropicWithNullKey() {
            when(request.getHeader("X-Session-Id")).thenReturn(null);
            when(request.getRequestURI()).thenReturn("/v1/messages");
            when(request.getRemoteAddr()).thenReturn("10.0.0.1");
            String result = extractor.extract(request, null, null);
            assertNotNull(result);
            assertTrue(result.startsWith("claude:"));
        }

        @Test
        @DisplayName("returns claude: prefix using remote IP when apiKey is blank")
        void anthropicWithBlankKey() {
            when(request.getHeader("X-Session-Id")).thenReturn(null);
            when(request.getRequestURI()).thenReturn("/v1/messages");
            when(request.getRemoteAddr()).thenReturn("10.0.0.1");
            String result = extractor.extract(request, null, "  ");
            assertNotNull(result);
            assertTrue(result.startsWith("claude:"));
        }

        @Test
        @DisplayName("returns null for Continue.dev (no header, no conversationId, not /v1/messages)")
        void continueDev() {
            when(request.getHeader("X-Session-Id")).thenReturn(null);
            when(request.getRequestURI()).thenReturn("/v1/chat/completions");
            String result = extractor.extract(request, null, null);
            assertNull(result);
        }

        @Test
        @DisplayName("X-Session-Id blank falls through to conversationId check")
        void blankXSessionIdFallsThrough() {
            when(request.getHeader("X-Session-Id")).thenReturn("  ");
            String result = extractor.extract(request, "conv-xyz", null);
            assertEquals("openwebui:conv-xyz", result);
        }

        @Test
        @DisplayName("blank conversationId falls through to URI check")
        void blankConversationIdFallsThrough() {
            when(request.getHeader("X-Session-Id")).thenReturn(null);
            when(request.getRequestURI()).thenReturn("/v1/messages");
            when(request.getRemoteAddr()).thenReturn("127.0.0.1");
            String result = extractor.extract(request, "  ", "local");
            assertTrue(result.startsWith("claude:"));
        }

        @Test
        @DisplayName("null requestURI falls through to null return (Continue.dev path)")
        void nullRequestUri() {
            when(request.getHeader("X-Session-Id")).thenReturn(null);
            when(request.getRequestURI()).thenReturn(null);
            String result = extractor.extract(request, null, null);
            assertNull(result); // null URI → condition false → Continue.dev null return
        }

        @Test
        @DisplayName("two calls with same key and hour bucket return the same session id")
        void sameKeyProducesSameId() {
            when(request.getHeader("X-Session-Id")).thenReturn(null);
            when(request.getRequestURI()).thenReturn("/v1/messages");
            String r1 = extractor.extract(request, null, "sk-ant-mykey");
            String r2 = extractor.extract(request, null, "sk-ant-mykey");
            assertEquals(r1, r2);
        }
    }

    // ── extractGemini ─────────────────────────────────────────────────────────

    @Nested
    @DisplayName("extractGemini")
    class ExtractGemini {

        @Test
        @DisplayName("returns X-Session-Id header value when present")
        void withSessionHeader() {
            when(request.getHeader("X-Session-Id")).thenReturn("gemini-session-abc");
            assertEquals("gemini-session-abc", extractor.extractGemini(request));
        }

        @Test
        @DisplayName("returns gemini: + remoteAddr when X-Session-Id is absent")
        void withoutSessionHeader() {
            when(request.getHeader("X-Session-Id")).thenReturn(null);
            when(request.getRemoteAddr()).thenReturn("10.0.0.5");
            assertEquals("gemini:10.0.0.5", extractor.extractGemini(request));
        }

        @Test
        @DisplayName("returns gemini: + remoteAddr when X-Session-Id is blank")
        void withBlankSessionHeader() {
            when(request.getHeader("X-Session-Id")).thenReturn("  ");
            when(request.getRemoteAddr()).thenReturn("10.0.0.6");
            assertEquals("gemini:10.0.0.6", extractor.extractGemini(request));
        }
    }
}
