/*
 * Copyright (C) 2026 Brian Lantz
 *
 * This program is free software: you can redistribute it and/or modify it under
 * the terms of the GNU General Public License as published by the Free Software
 * Foundation, either version 3 of the License, or (at your option) any later
 * version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY
 * WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A
 * PARTICULAR PURPOSE. See the GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License along with
 * this program. If not, see <https://www.gnu.org/licenses/>.
 */
package net.blantz.airouter.code;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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

  /** A caller that is neither this host nor Spock's (TEST-NET-1, on no machine). */
  private static final String OTHER_HOST = "192.0.2.50";

  /** The real rule with no Spock host: only this host may search. */
  private final CodeSearchAccess access = new CodeSearchAccess("");

  private final CodeSearchMcpFilter filter = new CodeSearchMcpFilter(access);
  private final List<String> passed = new ArrayList<>();

  private MockHttpServletResponse post(final String from, final String body) throws Exception {
    final MockHttpServletRequest request = new MockHttpServletRequest("POST", "/mcp");
    request.setRemoteAddr(from);
    request.setContent(body.getBytes(StandardCharsets.UTF_8));
    // Not the 200 a fresh response has, so an answer's own status shows.
    final MockHttpServletResponse response = new MockHttpServletResponse();
    response.setStatus(500);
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
    final MockHttpServletResponse response = post(OTHER_HOST, call("search_code"));
    // JSON-RPC carries the refusal in the body: the HTTP answer itself is a plain 200.
    assertEquals(200, response.getStatus());
    assertEquals("application/json;charset=UTF-8", response.getContentType());
    assertEquals("UTF-8", response.getCharacterEncoding());
    final JsonNode error = new ObjectMapper().readTree(response.getContentAsString());
    assertEquals(7, error.path("id").asInt());
    assertEquals(CodeSearchMcpFilter.REFUSED, error.path("error").path("code").asInt());
    assertTrue(passed.isEmpty());

    // In a batch, and without an id.
    final JsonNode batch =
        new ObjectMapper()
            .readTree(
                post(
                        OTHER_HOST,
                        "["
                            + call("web_search")
                            + ",{\"method\":\"tools/call\",\"params\":{\"name\":\"search_code\"}}]")
                    .getContentAsString());
    assertTrue(batch.path("id").isNull());
  }

  @Test
  @DisplayName("passes other tools, other messages and anything unreadable on, body intact")
  void passesOthers() throws Exception {
    post(OTHER_HOST, call("web_search"));
    post(OTHER_HOST, "{\"method\":\"tools/list\"}");
    post(OTHER_HOST, "not json");
    post(OTHER_HOST, "");
    // Naming the tool is not calling it.
    final String describe = "{\"method\":\"tools/describe\",\"params\":{\"name\":\"search_code\"}}";
    post(OTHER_HOST, describe);
    assertEquals(
        List.of(call("web_search"), "{\"method\":\"tools/list\"}", "not json", "", describe),
        passed);
  }

  @Test
  @DisplayName("an allowed caller isn't read; GETs and other paths aren't filtered")
  void allowedAndSkipped() throws Exception {
    post("127.0.0.1", call("search_code"));
    assertEquals(List.of(call("search_code")), passed);
    assertTrue(filter.shouldNotFilter(new MockHttpServletRequest("GET", "/mcp")));
    assertTrue(filter.shouldNotFilter(new MockHttpServletRequest("POST", "/v1/messages")));
  }

  @Test
  @DisplayName("the replayed body reads as a stream, a reader and its length; async is refused")
  void replayed() throws Exception {
    final MockHttpServletRequest request = new MockHttpServletRequest("POST", "/mcp");
    request.setRemoteAddr(OTHER_HOST);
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
          assertFalse(in.isFinished(), "not finished before it is read");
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
