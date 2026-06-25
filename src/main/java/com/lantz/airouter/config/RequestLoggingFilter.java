package com.lantz.airouter.config;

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
