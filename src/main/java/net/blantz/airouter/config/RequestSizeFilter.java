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
package net.blantz.airouter.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Refuses a request whose body is larger than {@code router.max-request-bytes} (Ai-router#43).
 * Tomcat limits form posts and multipart uploads but not a JSON body, and every chat request is
 * read whole into memory, so without a cap one request could fill the heap.
 *
 * <p>A request that states its length is refused with 413 before anything is read. One that doesn't
 * (chunked) is read through a counting stream that fails once the cap is passed, which Spring
 * answers as a request it couldn't read. Zero or less switches the cap off.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class RequestSizeFilter extends OncePerRequestFilter {

  private final long maxBytes;

  /**
   * Creates the filter.
   *
   * @param maxBytes the largest body accepted, in bytes ({@code router.max-request-bytes}, default
   *     64 MB: a chat with a few photos in it fits several times over)
   */
  public RequestSizeFilter(@Value("${router.max-request-bytes:67108864}") final long maxBytes) {
    super();
    this.maxBytes = maxBytes;
  }

  @Override
  protected boolean shouldNotFilter(final HttpServletRequest request) {
    return maxBytes <= 0;
  }

  @Override
  protected void doFilterInternal(
      final HttpServletRequest request, final HttpServletResponse response, final FilterChain chain)
      throws ServletException, IOException {
    final long stated = request.getContentLengthLong();
    if (stated > maxBytes) {
      response.setStatus(HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE);
      response.setContentType(MediaType.APPLICATION_JSON_VALUE);
      response.setCharacterEncoding(StandardCharsets.UTF_8.name());
      response
          .getWriter()
          .write(
              "{\"error\":{\"type\":\"request_too_large\",\"message\":\"The request body is "
                  + stated
                  + " bytes; the most this server accepts is "
                  + maxBytes
                  + ".\"}}");
      return;
    }
    chain.doFilter(stated < 0 ? new Capped(request, maxBytes) : request, response);
  }

  /** A request whose body can be read only up to the cap. */
  static final class Capped extends HttpServletRequestWrapper {

    private final long maxBytes;

    Capped(final HttpServletRequest request, final long maxBytes) {
      super(request);
      this.maxBytes = maxBytes;
    }

    @Override
    public ServletInputStream getInputStream() throws IOException {
      return new Counting(super.getInputStream(), maxBytes);
    }

    @Override
    public BufferedReader getReader() throws IOException {
      final String encoding = getCharacterEncoding();
      return new BufferedReader(
          new InputStreamReader(
              getInputStream(),
              encoding == null ? StandardCharsets.UTF_8 : Charset.forName(encoding)));
    }
  }

  /** The body's stream, failing the read that passes the cap. */
  static final class Counting extends ServletInputStream {

    private final ServletInputStream in;
    private final long maxBytes;
    private long read;

    Counting(final ServletInputStream in, final long maxBytes) {
      super();
      this.in = in;
      this.maxBytes = maxBytes;
    }

    @Override
    public int read() throws IOException {
      final int b = in.read();
      if (b >= 0) count(1);
      return b;
    }

    @Override
    public int read(final byte[] buffer, final int off, final int len) throws IOException {
      final int n = in.read(buffer, off, len);
      if (n > 0) count(n);
      return n;
    }

    private void count(final int n) throws IOException {
      read += n;
      if (read > maxBytes) {
        throw new IOException(
            "The request body is larger than the " + maxBytes + " bytes this server accepts.");
      }
    }

    @Override
    public boolean isFinished() {
      return in.isFinished();
    }

    @Override
    public boolean isReady() {
      return in.isReady();
    }

    @Override
    public void setReadListener(final ReadListener listener) {
      in.setReadListener(listener);
    }

    @Override
    public void close() throws IOException {
      in.close();
    }
  }
}
