package com.lantz.airouter.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Serves the cluster dashboard ({@code static/index.html}) at {@code /} for browsers.
 *
 * <p>{@code GET /} also belongs to the Ollama protocol: frontend-protocols' {@code
 * OllamaController} answers it with the plain-text {@code "Ollama is running"} that Ollama clients
 * use as a health check, and that explicit mapping wins over Spring Boot's welcome page. Browsers
 * always list {@code text/html} in their {@code Accept} header and Ollama clients never do, so a
 * browser's {@code GET /} is forwarded to the dashboard here and everything else falls through to
 * the Ollama handler unchanged.
 */
@Component
public class DashboardRootFilter extends OncePerRequestFilter {

  /** The dashboard page, served from {@code src/main/resources/static}. */
  static final String DASHBOARD = "/index.html";

  @Override
  protected boolean shouldNotFilter(final HttpServletRequest request) {
    String accept = request.getHeader(HttpHeaders.ACCEPT);
    return !"GET".equals(request.getMethod())
        || !"/".equals(request.getRequestURI())
        || accept == null
        || !accept.contains(MediaType.TEXT_HTML_VALUE);
  }

  @Override
  protected void doFilterInternal(
      final HttpServletRequest request, final HttpServletResponse response, final FilterChain chain)
      throws ServletException, IOException {
    request.getRequestDispatcher(DASHBOARD).forward(request, response);
  }
}
