package com.lantz.airouter.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class DashboardRootFilterTest {

  private static final String BROWSER_ACCEPT =
      "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8";

  private final DashboardRootFilter filter = new DashboardRootFilter();

  @Test
  void browserGetOfRootIsForwardedToTheDashboard() throws Exception {
    MockHttpServletRequest request = new MockHttpServletRequest("GET", "/");
    request.addHeader("Accept", BROWSER_ACCEPT);
    MockHttpServletResponse response = new MockHttpServletResponse();
    MockFilterChain chain = new MockFilterChain();

    filter.doFilter(request, response, chain);

    assertThat(response.getForwardedUrl()).isEqualTo(DashboardRootFilter.DASHBOARD);
    assertThat(chain.getRequest()).as("the Ollama handler is not reached").isNull();
  }

  /** Ollama clients, curl and every non-GET or non-root request keep their normal handling. */
  @ParameterizedTest
  @CsvSource({
    "GET,  /,           */*",
    "GET,  /,           application/json",
    "GET,  /,           ''",
    "HEAD, /,           " + BROWSER_ACCEPT,
    "GET,  /api/tags,   " + BROWSER_ACCEPT,
    "GET,  /index.html, " + BROWSER_ACCEPT
  })
  void otherRequestsPassThrough(String method, String uri, String accept) throws Exception {
    MockHttpServletRequest request = new MockHttpServletRequest(method, uri);
    if (!accept.isEmpty()) {
      request.addHeader("Accept", accept);
    }
    MockHttpServletResponse response = new MockHttpServletResponse();
    MockFilterChain chain = new MockFilterChain();

    filter.doFilter(request, response, chain);

    assertThat(response.getForwardedUrl()).isNull();
    assertThat(chain.getRequest()).isSameAs(request);
  }
}
