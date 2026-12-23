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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Refuses an MCP {@code tools/call} of {@code search_code} from a caller {@link CodeSearchAccess}
 * doesn't allow (Ai-router#24). The MCP server runs tools off the request's thread, so the check is
 * made here, on {@code POST /mcp}, before the body reaches it: only a request from another host is
 * read, and it is passed on unchanged unless it calls {@code search_code} (alone or in a batch). A
 * refused call gets a JSON-RPC error naming the rule; every other tool works from anywhere.
 */
@Component
@ConditionalOnBooleanProperty(name = "cluster.code-search.enabled", matchIfMissing = true)
public class CodeSearchMcpFilter extends OncePerRequestFilter {

  private static final Logger log = LoggerFactory.getLogger(CodeSearchMcpFilter.class);

  /** The tool's MCP name. */
  static final String TOOL = "search_code";

  /** The JSON-RPC error code of a refused call (implementation-defined server error range). */
  static final int REFUSED = -32001;

  private static final int MAX_BODY_BYTES = 16 * 1024 * 1024;

  private final CodeSearchAccess access;
  private final ObjectMapper mapper = new ObjectMapper();

  /**
   * Creates the filter.
   *
   * @param access who may search
   */
  public CodeSearchMcpFilter(final CodeSearchAccess access) {
    super();
    this.access = access;
  }

  @Override
  protected boolean shouldNotFilter(final @NonNull HttpServletRequest request) {
    return !"POST".equals(request.getMethod()) || !"/mcp".equals(request.getRequestURI());
  }

  @Override
  protected void doFilterInternal(
      final @NonNull HttpServletRequest request,
      final @NonNull HttpServletResponse response,
      final @NonNull FilterChain chain)
      throws ServletException, IOException {
    if (access.allowed(request.getRemoteAddr())) {
      chain.doFilter(request, response);
      return;
    }
    final byte[] body = request.getInputStream().readNBytes(MAX_BODY_BYTES);
    final JsonNode call = searchCall(body);
    if (call == null) {
      chain.doFilter(new Replayed(request, body), response);
      return;
    }
    log.warn(
        "search_code refused for {}: code search is for this host and Spock only",
        request.getRemoteAddr());
    final ObjectNode error = mapper.createObjectNode().put("jsonrpc", "2.0");
    error.set("id", call.path("id").isMissingNode() ? mapper.nullNode() : call.get("id"));
    error
        .putObject("error")
        .put("code", REFUSED)
        .put(
            "message",
            "search_code is only available on the router's host and to Spock (Ai-router#24)");
    response.setStatus(HttpServletResponse.SC_OK);
    response.setContentType("application/json");
    response.setCharacterEncoding(StandardCharsets.UTF_8.name());
    response.getWriter().write(mapper.writeValueAsString(error));
  }

  /** The {@code tools/call} of {@code search_code} in a body (one message or a batch), or null. */
  private @Nullable JsonNode searchCall(final byte[] body) {
    final JsonNode root;
    try {
      root = mapper.readTree(body);
    } catch (IOException e) {
      return null; // not JSON: the MCP server answers it
    }
    if (root == null) return null;
    for (final JsonNode message : root.isArray() ? root : java.util.List.of(root)) {
      if ("tools/call".equals(message.path("method").asText())
          && TOOL.equals(message.path("params").path("name").asText())) {
        return message;
      }
    }
    return null;
  }

  /** The request with its body read, so the MCP server reads it again. */
  private static final class Replayed extends HttpServletRequestWrapper {
    private final byte[] body;

    Replayed(final HttpServletRequest request, final byte[] body) {
      super(request);
      this.body = body.clone();
    }

    @Override
    public ServletInputStream getInputStream() {
      final ByteArrayInputStream in = new ByteArrayInputStream(body);
      return new ServletInputStream() {
        @Override
        public int read() {
          return in.read();
        }

        @Override
        public int read(final byte[] b, final int off, final int len) {
          return in.read(b, off, len);
        }

        @Override
        public boolean isFinished() {
          return in.available() == 0;
        }

        @Override
        public boolean isReady() {
          return true;
        }

        @Override
        public void setReadListener(final ReadListener listener) {
          throw new UnsupportedOperationException("synchronous only");
        }
      };
    }

    @Override
    public BufferedReader getReader() {
      return new BufferedReader(new InputStreamReader(getInputStream(), StandardCharsets.UTF_8));
    }

    @Override
    public int getContentLength() {
      return body.length;
    }

    @Override
    public long getContentLengthLong() {
      return body.length;
    }
  }
}
