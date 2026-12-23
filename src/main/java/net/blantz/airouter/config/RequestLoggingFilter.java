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
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.jspecify.annotations.NonNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ContentCachingRequestWrapper;

/**
 * Logs every inbound HTTP request at INFO level: method, URI, and the first 4 KB of the body. Uses
 * {@link ContentCachingRequestWrapper} so the body can be read without consuming the stream that
 * the downstream controller also needs to read.
 *
 * <p>Controlled by {@code logging.requests.enabled} (default {@code true}). Set to {@code false} in
 * application.properties to silence it.
 */
public class RequestLoggingFilter extends OncePerRequestFilter {

  private static final Logger log = LoggerFactory.getLogger(RequestLoggingFilter.class);
  private static final int MAX_BODY_BYTES = 4096;

  private final boolean enabled;

  /**
   * Creates a {@code RequestLoggingFilter}.
   *
   * @param enabled {@code true} to log requests; {@code false} to pass through silently
   */
  public RequestLoggingFilter(final boolean enabled) {
    super();
    this.enabled = enabled;
  }

  @Override
  protected void doFilterInternal(
      final @NonNull HttpServletRequest request,
      final @NonNull HttpServletResponse response,
      final @NonNull FilterChain chain)
      throws ServletException, IOException {
    if (!enabled) {
      chain.doFilter(request, response);
      return;
    }

    final ContentCachingRequestWrapper wrapped =
        new ContentCachingRequestWrapper(request, MAX_BODY_BYTES);
    try {
      chain.doFilter(wrapped, response);
    } finally {
      final byte[] buf = wrapped.getContentAsByteArray();
      final String body =
          buf.length == 0
              ? ""
              : new String(buf, 0, Math.min(buf.length, MAX_BODY_BYTES), StandardCharsets.UTF_8);
      log.info(
          "REQUEST {} {} | body={}",
          request.getMethod(),
          request.getRequestURI(),
          body.isBlank() ? "(empty)" : body);
    }
  }
}
