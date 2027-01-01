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
package net.blantz.airouter.reference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;
import net.blantz.airouter.reference.ReferenceSearchService.Outcome;
import net.blantz.airouter.reference.ReferenceSearchService.Passage;
import net.blantz.airouter.reference.ReferenceSearchService.Result;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

class ReferenceSearchControllerTest {

  private final ReferenceSearchService search = mock(ReferenceSearchService.class);
  private final ReferenceSearchController controller =
      new ReferenceSearchController(search, new ReferenceSearchProperties());

  private static MockHttpServletRequest fromHome() {
    final MockHttpServletRequest request = new MockHttpServletRequest();
    request.setRemoteAddr("10.0.1.252");
    return request;
  }

  @Test
  void passagesComeBackWithTheirSourcePathAndScore() {
    final Passage passage =
        new Passage("openjdk-jeps", "openjdk-jeps/jeps-395.html", "", 0.97, 0.69f, "JEP 395");
    when(search.search("records", List.of("openjdk-jeps"), 3))
        .thenReturn(new Result(Outcome.FOUND, "", "reference", true, List.of(passage)));
    when(search.sources()).thenReturn(List.of("openjdk-jeps", "python-peps"));

    final ResponseEntity<Map<String, Object>> response =
        controller.search("records", List.of("openjdk-jeps"), 3, fromHome());

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(response.getBody())
        .containsEntry("available", true)
        .containsEntry("reason", "")
        .containsEntry("collection", "reference")
        .containsEntry("reranked", true)
        .containsEntry("sources", List.of("openjdk-jeps", "python-peps"))
        .containsEntry("passages", List.of(passage));
  }

  @Test
  void theDefaultLimitAndEverySourceWhenNoneIsNamed() {
    when(search.search("q", List.of(), 5))
        .thenReturn(
            new Result(
                Outcome.FOUND, "no passage matched the question", "reference", false, List.of()));

    final ResponseEntity<Map<String, Object>> response =
        controller.search("q", null, null, fromHome());

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    assertThat(response.getBody()).containsEntry("reason", "no passage matched the question");
  }

  @Test
  void notAvailableIsA503ThatSaysWhy() {
    when(search.search("q", List.of(), 5))
        .thenReturn(
            new Result(
                Outcome.NOT_AVAILABLE,
                "Qdrant could not be reached",
                "reference",
                false,
                List.of()));

    final ResponseEntity<Map<String, Object>> response =
        controller.search("q", null, null, fromHome());

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
    assertThat(response.getBody())
        .containsEntry("available", false)
        .containsEntry("reason", "Qdrant could not be reached")
        .containsEntry("passages", List.of());
  }

  @Test
  void aRefusedRequestIsA400() {
    when(search.search(null, List.of(), 5))
        .thenReturn(
            new Result(Outcome.REFUSED, "no question was given", "reference", false, List.of()));

    final ResponseEntity<Map<String, Object>> response =
        controller.search(null, null, null, fromHome());

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    assertThat(response.getBody()).containsEntry("reason", "no question was given");
  }

  @Test
  void aRequestThroughTheReverseProxyIsRefusedBeforeAnythingIsSearched() {
    final MockHttpServletRequest outside = fromHome();
    outside.addHeader("X-Forwarded-For", "203.0.113.9");

    final ResponseEntity<Map<String, Object>> response =
        controller.search("q", null, null, outside);

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    assertThat(response.getBody()).isNull();
    verifyNoInteractions(search);
  }
}
