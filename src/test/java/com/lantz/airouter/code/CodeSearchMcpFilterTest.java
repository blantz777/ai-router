package com.lantz.airouter.code;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.ServletRequest;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

@DisplayName("CodeSearchMcpFilter")
class CodeSearchMcpFilterTest {

  private final CodeSearchAccess access = mock(CodeSearchAccess.class);
  private final CodeSearchMcpFilter filter = new CodeSearchMcpFilter(access);
  private final List<String> passed = new ArrayList<>();

  private MockHttpServletResponse post(final String from, final String body) throws Exception {
    final MockHttpServletRequest request = new MockHttpServletRequest("POST", "/mcp");
    request.setRemoteAddr(from);
    request.setContent(body.getBytes(StandardCharsets.UTF_8));
    final MockHttpServletResponse response = new MockHttpServletResponse();
    filter.doFilter(request, response, (req, res) -> passed.add(read(req)));
    return response;
  }

  private static String read(final ServletRequest req) throws java.io.IOException {
    final String viaStream =
        new String(req.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    return viaStream.isEmpty() ? "" : viaStream;
  }

  private static String call(final String tool) {
    return "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/call\",\"params\":{\"name\":\""
        + tool
        + "\",\"arguments\":{}}}";
  }

  @Test
  @DisplayName("refuses search_code from another host with a JSON-RPC error")
  void refuses() throws Exception {
    final MockHttpServletResponse response = post("10.0.1.50", call("search_code"));
    final JsonNode error = new ObjectMapper().readTree(response.getContentAsString());
    assertEquals(7, error.path("id").asInt());
    assertEquals(CodeSearchMcpFilter.REFUSED, error.path("error").path("code").asInt());
    assertTrue(passed.isEmpty());

    // In a batch, and without an id.
    final JsonNode batch =
        new ObjectMapper()
            .readTree(
                post(
                        "10.0.1.50",
                        "["
                            + call("web_search")
                            + ",{\"method\":\"tools/call\",\"params\":{\"name\":\"search_code\"}}]")
                    .getContentAsString());
    assertTrue(batch.path("id").isNull());
  }

  @Test
  @DisplayName("passes other tools, other messages and anything unreadable on, body intact")
  void passesOthers() throws Exception {
    post("10.0.1.50", call("web_search"));
    post("10.0.1.50", "{\"method\":\"tools/list\"}");
    post("10.0.1.50", "not json");
    post("10.0.1.50", "");
    assertEquals(
        List.of(call("web_search"), "{\"method\":\"tools/list\"}", "not json", ""), passed);
  }

  @Test
  @DisplayName("an allowed caller isn't read; GETs and other paths aren't filtered")
  void allowedAndSkipped() throws Exception {
    when(access.allowed("127.0.0.1")).thenReturn(true);
    post("127.0.0.1", call("search_code"));
    assertEquals(List.of(call("search_code")), passed);
    assertTrue(filter.shouldNotFilter(new MockHttpServletRequest("GET", "/mcp")));
    assertTrue(filter.shouldNotFilter(new MockHttpServletRequest("POST", "/v1/messages")));
  }

  @Test
  @DisplayName("the replayed body reads as a stream, a reader and its length; async is refused")
  void replayed() throws Exception {
    final MockHttpServletRequest request = new MockHttpServletRequest("POST", "/mcp");
    request.setRemoteAddr("10.0.1.50");
    request.setContent("{\"a\":1}".getBytes(StandardCharsets.UTF_8));
    filter.doFilter(
        request,
        new MockHttpServletResponse(),
        (req, res) -> {
          assertEquals(7, req.getContentLength());
          assertEquals(7L, req.getContentLengthLong());
          assertEquals(
              "{\"a\":1}", ((jakarta.servlet.http.HttpServletRequest) req).getReader().readLine());
          final var in = req.getInputStream();
          assertEquals("{\"a\":1}", new String(in.readAllBytes(), StandardCharsets.UTF_8));
          assertTrue(in.isFinished());
          assertTrue(in.isReady());
          assertEquals(-1, in.read());
          assertEquals(-1, in.read(new byte[4], 0, 4));
          assertThrows(UnsupportedOperationException.class, () -> in.setReadListener(null));
          passed.add("ok");
        });
    assertEquals(List.of("ok"), passed);
  }
}
