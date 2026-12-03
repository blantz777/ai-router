package com.lantz.airouter.code;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import jakarta.servlet.http.HttpServletResponse;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

@DisplayName("CodeSearchMcpFilter (edge cases)")
class CodeSearchMcpFilterMutationTest {

  private final CodeSearchMcpFilter filter = new CodeSearchMcpFilter(mock(CodeSearchAccess.class));

  private static MockHttpServletRequest request(final String body) {
    final MockHttpServletRequest request = new MockHttpServletRequest("POST", "/mcp");
    request.setRemoteAddr("10.0.1.50");
    request.setContent(body.getBytes(StandardCharsets.UTF_8));
    return request;
  }

  @Test
  @DisplayName("the refusal is a 200 JSON response in UTF-8")
  void refusalHeaders() throws Exception {
    final HttpServletResponse response = mock(HttpServletResponse.class);
    final StringWriter written = new StringWriter();
    when(response.getWriter()).thenReturn(new PrintWriter(written));
    filter.doFilter(
        request("{\"method\":\"tools/call\",\"params\":{\"name\":\"search_code\"}}"),
        response,
        (req, res) -> {
          throw new AssertionError("passed on");
        });
    verify(response).setStatus(200);
    verify(response).setContentType("application/json");
    verify(response).setCharacterEncoding("UTF-8");
    assertTrue(written.toString().contains("\"error\""));
  }

  @Test
  @DisplayName("search_code named outside a tools/call passes on")
  void otherMethodPasses() throws Exception {
    final List<String> passed = new ArrayList<>();
    filter.doFilter(
        request("{\"method\":\"tools/describe\",\"params\":{\"name\":\"search_code\"}}"),
        new MockHttpServletResponse(),
        (req, res) -> passed.add("passed"));
    assertEquals(List.of("passed"), passed);
  }

  @Test
  @DisplayName("the replayed stream isn't finished before it is read")
  void notFinishedBeforeRead() throws Exception {
    final List<Boolean> finished = new ArrayList<>();
    filter.doFilter(
        request("{\"a\":1}"),
        new MockHttpServletResponse(),
        (req, res) -> finished.add(req.getInputStream().isFinished()));
    assertEquals(List.of(false), finished);
    assertFalse(finished.get(0));
  }
}
