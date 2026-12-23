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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("CodeSearchController")
class CodeSearchControllerTest {

  private final CodeSearchService search = mock(CodeSearchService.class);
  private final CodeIndexer indexer = mock(CodeIndexer.class);
  private final CodeSearchAccess access = mock(CodeSearchAccess.class);
  private final CodeSearchController controller =
      new CodeSearchController(search, indexer, new CodeSearchProperties(), access);

  private static org.springframework.mock.web.MockHttpServletRequest from(final String address) {
    final var request = new org.springframework.mock.web.MockHttpServletRequest();
    request.setRemoteAddr(address);
    return request;
  }

  @Test
  @DisplayName("search uses the default limit, clamps a given one, and passes the filters")
  void search() throws Exception {
    final List<CodeSearchService.CodeHit> hits = List.of(CodeContextRetrieverTest.hit(""));
    when(search.search("q", null, false, 8, 0.2, true)).thenReturn(hits);
    when(search.search("q", "r", true, 50, 0.2, true)).thenReturn(hits);
    when(search.search("q", "r", true, 1, 0.2, true)).thenReturn(List.of());
    when(access.allowed("127.0.0.1")).thenReturn(true);
    assertSame(hits, controller.search("q", null, false, null, true, from("127.0.0.1")).getBody());
    assertSame(hits, controller.search("q", "r", true, 500, true, from("127.0.0.1")).getBody());
    assertEquals(
        List.of(), controller.search("q", "r", true, 0, true, from("127.0.0.1")).getBody());
  }

  @Test
  @DisplayName("search refuses a caller other than this host or Spock's with 403")
  void searchRefused() throws Exception {
    assertEquals(
        403,
        controller.search("q", null, false, null, true, from("10.0.1.50")).getStatusCode().value());
    org.mockito.Mockito.verifyNoInteractions(search);
  }

  @Test
  @DisplayName("status is the indexer's; index queues a run and answers 202")
  void statusAndIndex() {
    final CodeIndexer.Status status =
        new CodeIndexer.Status("code_v1", false, null, 0, null, Map.of());
    when(indexer.status()).thenReturn(status);
    assertSame(status, controller.status());
    final var response = controller.index();
    assertEquals(202, response.getStatusCode().value());
    assertEquals(Map.of("queued", true), response.getBody());
    verify(indexer).requestRun();
  }
}
