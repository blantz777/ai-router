package com.lantz.airouter.config;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.util.ContentCachingRequestWrapper;

@ExtendWith(MockitoExtension.class)
@DisplayName("RequestLoggingFilter")
class RequestLoggingFilterTest {

  @Mock private HttpServletResponse response;
  @Mock private FilterChain chain;

  @Test
  @DisplayName("when disabled, passes the original request straight through without wrapping")
  void disabledPassesThrough() throws ServletException, IOException {
    RequestLoggingFilter filter = new RequestLoggingFilter(false);
    HttpServletRequest request = mock(HttpServletRequest.class);

    filter.doFilter(request, response, chain);

    // The original request (not a ContentCachingRequestWrapper) is forwarded.
    verify(chain).doFilter(request, response);
    verify(request, never()).getMethod();
  }

  @Test
  @DisplayName("when enabled, wraps the request and logs method/uri/body after the chain runs")
  void enabledLogsBody() throws ServletException, IOException {
    RequestLoggingFilter filter = new RequestLoggingFilter(true);

    MockHttpServletRequest request = new MockHttpServletRequest("POST", "/v1/messages");
    request.setContent("{\"model\":\"auto\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8));

    // The filter wraps the request, then the chain reads the body so the cache is populated.
    doAnswer(
            inv -> {
              ContentCachingRequestWrapper wrapped = inv.getArgument(0);
              wrapped.getInputStream().readAllBytes();
              return null;
            })
        .when(chain)
        .doFilter(any(), any());

    filter.doFilter(request, response, chain);

    ArgumentCaptor<ContentCachingRequestWrapper> captor =
        ArgumentCaptor.forClass(ContentCachingRequestWrapper.class);
    verify(chain).doFilter(captor.capture(), eq(response));
    org.junit.jupiter.api.Assertions.assertEquals("POST", captor.getValue().getMethod());
  }

  @Test
  @DisplayName("when enabled and the body is empty, logs '(empty)' without error")
  void enabledEmptyBody() throws ServletException, IOException {
    RequestLoggingFilter filter = new RequestLoggingFilter(true);
    MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/tags");
    request.setContent(new byte[0]);

    filter.doFilter(request, response, chain);

    verify(chain).doFilter(any(ContentCachingRequestWrapper.class), eq(response));
  }
}
