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

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.util.ContentCachingRequestWrapper;

@DisplayName("RequestLoggingFilter")
class RequestLoggingFilterTest {

  private final MockHttpServletResponse response = new MockHttpServletResponse();

  /** The requests the rest of the chain was given. */
  private final List<ServletRequest> forwarded = new ArrayList<>();

  /** Runs an enabled filter over the request, the chain reading the body as a controller would. */
  private List<String> logged(final MockHttpServletRequest request)
      throws ServletException, IOException {
    try (LogCapture log = new LogCapture(RequestLoggingFilter.class)) {
      new RequestLoggingFilter(true)
          .doFilter(
              request,
              response,
              (req, res) -> {
                forwarded.add(req);
                req.getInputStream().readAllBytes();
              });
      return log.lines();
    }
  }

  private static MockHttpServletRequest request(
      final String method, final String uri, final String body) {
    final MockHttpServletRequest request = new MockHttpServletRequest(method, uri);
    request.setContent(body.getBytes(StandardCharsets.UTF_8));
    return request;
  }

  @Test
  @DisplayName("when disabled, passes the original request straight through without wrapping")
  void disabledPassesThrough() throws ServletException, IOException {
    RequestLoggingFilter filter = new RequestLoggingFilter(false);
    HttpServletRequest request = mock(HttpServletRequest.class);
    FilterChain chain = mock(FilterChain.class);

    filter.doFilter(request, response, chain);

    // The original request (not a ContentCachingRequestWrapper) is forwarded.
    verify(chain).doFilter(request, response);
    verify(request, never()).getMethod();
  }

  @Test
  @DisplayName("when enabled, wraps the request and logs method/uri/body after the chain runs")
  void theBodyIsLoggedAsTheChainReadIt() throws ServletException, IOException {
    assertThat(logged(request("POST", "/v1/messages", "{\"a\":1}")))
        .containsExactly("REQUEST POST /v1/messages | body={\"a\":1}");

    assertThat(forwarded).hasSize(1);
    assertThat(forwarded.get(0)).isInstanceOf(ContentCachingRequestWrapper.class);
    assertThat(((HttpServletRequest) forwarded.get(0)).getMethod()).isEqualTo("POST");
  }

  @Test
  @DisplayName("when enabled and the body is empty or blank, logs '(empty)'")
  void anEmptyOrBlankBodyIsLoggedAsEmpty() throws ServletException, IOException {
    assertThat(logged(request("POST", "/v1/messages", "")))
        .containsExactly("REQUEST POST /v1/messages | body=(empty)");
    assertThat(logged(request("POST", "/v1/messages", " ")))
        .containsExactly("REQUEST POST /v1/messages | body=(empty)");
    assertThat(logged(request("GET", "/api/tags", "")))
        .containsExactly("REQUEST GET /api/tags | body=(empty)");

    assertThat(forwarded).hasSize(3).allMatch(ContentCachingRequestWrapper.class::isInstance);
  }
}
