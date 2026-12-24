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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

@DisplayName("RequestSizeFilter")
class RequestSizeFilterTest {

  private final RequestSizeFilter filter = new RequestSizeFilter(10);
  private final MockHttpServletResponse response = new MockHttpServletResponse();
  private final MockFilterChain chain = new MockFilterChain();

  private static MockHttpServletRequest post(final String body) {
    final MockHttpServletRequest request = new MockHttpServletRequest("POST", "/v1/chat");
    request.setContent(body.getBytes(StandardCharsets.UTF_8));
    return request;
  }

  /** A request that doesn't state its length, as a chunked one. */
  private static MockHttpServletRequest chunked(final String body) {
    final MockHttpServletRequest request =
        new MockHttpServletRequest("POST", "/v1/chat") {
          @Override
          public long getContentLengthLong() {
            return -1;
          }
        };
    request.setContent(body.getBytes(StandardCharsets.UTF_8));
    return request;
  }

  @Test
  @DisplayName("a body over the cap is refused with 413 and never reaches the handler")
  void refusesAStatedLengthOverTheCap() throws Exception {
    filter.doFilter(post("12345678901"), response, chain);

    assertEquals(413, response.getStatus());
    assertEquals("application/json;charset=UTF-8", response.getContentType());
    assertEquals(
        "{\"error\":{\"type\":\"request_too_large\",\"message\":\"The request body is 11 bytes;"
            + " the most this server accepts is 10.\"}}",
        response.getContentAsString());
    assertNull(chain.getRequest());
  }

  @Test
  @DisplayName("a body exactly at the cap passes untouched")
  void passesABodyAtTheCap() throws Exception {
    final MockHttpServletRequest request = post("1234567890");

    filter.doFilter(request, response, chain);

    assertEquals(200, response.getStatus());
    assertSame(request, chain.getRequest());
  }

  @Test
  @DisplayName("a body of unknown length is read through a stream that fails past the cap")
  void capsABodyOfUnknownLength() throws Exception {
    filter.doFilter(chunked("12345678901"), response, chain);

    final HttpServletRequest seen = (HttpServletRequest) chain.getRequest();
    assertNotNull(seen);
    final IOException e =
        assertThrows(IOException.class, () -> seen.getInputStream().readAllBytes());
    assertEquals(
        "The request body is larger than the 10 bytes this server accepts.", e.getMessage());

    final MockFilterChain second = new MockFilterChain();
    filter.doFilter(chunked("12345678901"), new MockHttpServletResponse(), second);
    final HttpServletRequest again = (HttpServletRequest) second.getRequest();
    assertThrows(IOException.class, () -> again.getReader().readLine());
  }

  @Test
  @DisplayName("a body of unknown length within the cap reads whole, by stream and by reader")
  void readsABodyOfUnknownLengthWithinTheCap() throws Exception {
    filter.doFilter(chunked("1234567890"), response, chain);
    final HttpServletRequest seen = (HttpServletRequest) chain.getRequest();

    assertEquals(
        "1234567890", new String(seen.getInputStream().readAllBytes(), StandardCharsets.UTF_8));

    final MockFilterChain second = new MockFilterChain();
    final MockHttpServletRequest latin = chunked("h\u00e9");
    latin.setContent("h\u00e9".getBytes(StandardCharsets.ISO_8859_1));
    latin.setCharacterEncoding("ISO-8859-1");
    filter.doFilter(latin, new MockHttpServletResponse(), second);
    assertEquals("h\u00e9", ((HttpServletRequest) second.getRequest()).getReader().readLine());

    final MockFilterChain third = new MockFilterChain();
    filter.doFilter(chunked("h\u00e9"), new MockHttpServletResponse(), third);
    assertEquals("h\u00e9", ((HttpServletRequest) third.getRequest()).getReader().readLine());
  }

  @Test
  @DisplayName("reading byte by byte counts too, and the end of the body is not counted")
  void countsSingleBytes() throws Exception {
    filter.doFilter(chunked("12345678901"), response, chain);
    final ServletInputStream in = ((HttpServletRequest) chain.getRequest()).getInputStream();
    for (int i = 0; i < 10; i++) assertEquals('0' + (i + 1) % 10, in.read());

    assertThrows(IOException.class, in::read);

    final MockFilterChain ok = new MockFilterChain();
    filter.doFilter(chunked("1234567890"), new MockHttpServletResponse(), ok);
    final ServletInputStream whole = ((HttpServletRequest) ok.getRequest()).getInputStream();
    for (int i = 0; i < 10; i++) whole.read();
    assertEquals(-1, whole.read());
    assertEquals(-1, whole.read(new byte[4], 0, 4));
  }

  @Test
  @DisplayName("a cap of zero or less switches the filter off")
  void offAtZero() throws Exception {
    final MockHttpServletRequest request = post("12345678901");

    new RequestSizeFilter(0).doFilter(request, response, chain);

    assertSame(request, chain.getRequest());
    assertTrue(new RequestSizeFilter(-1).shouldNotFilter(request));
    assertFalse(new RequestSizeFilter(1).shouldNotFilter(request));
  }

  @Test
  @DisplayName("the counting stream passes the servlet calls on to the body's own stream")
  void delegates() throws Exception {
    final ServletInputStream in = mock(ServletInputStream.class);
    when(in.isFinished()).thenReturn(true);
    when(in.isReady()).thenReturn(true);
    final ReadListener listener = mock(ReadListener.class);
    final RequestSizeFilter.Counting counting = new RequestSizeFilter.Counting(in, 10);

    assertTrue(counting.isFinished());
    assertTrue(counting.isReady());
    counting.setReadListener(listener);
    counting.close();

    verify(in).setReadListener(listener);
    verify(in).close();
  }

  @Test
  @DisplayName("the counting stream reports not finished and not ready as the body's stream does")
  void delegatesFalse() {
    final ServletInputStream in = mock(ServletInputStream.class);
    final RequestSizeFilter.Counting counting = new RequestSizeFilter.Counting(in, 10);

    assertFalse(counting.isFinished());
    assertFalse(counting.isReady());
  }

  @Test
  @DisplayName("a zero byte counts like any other")
  void countsAZeroByte() throws Exception {
    final MockHttpServletRequest request = chunked("");
    request.setContent(new byte[11]);
    filter.doFilter(request, response, chain);
    final ServletInputStream in = ((HttpServletRequest) chain.getRequest()).getInputStream();
    for (int i = 0; i < 10; i++) assertEquals(0, in.read());

    assertThrows(IOException.class, in::read);
  }

  @Test
  @DisplayName("a request that states an empty body passes as it is")
  void passesAnEmptyBody() throws Exception {
    final MockHttpServletRequest request = post("");

    filter.doFilter(request, response, chain);

    assertSame(request, chain.getRequest());
  }
}
