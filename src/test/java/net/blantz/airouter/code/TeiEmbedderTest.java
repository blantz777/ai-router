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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Flow;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

@DisplayName("TeiEmbedder")
class TeiEmbedderTest {

  private final HttpClient http = mock(HttpClient.class);
  private final TeiEmbedder embedder =
      new TeiEmbedder("http://host:8090/", "Q: ", Duration.ofSeconds(5), http);

  @AfterEach
  void clearInterrupt() {
    Thread.interrupted();
  }

  @SuppressWarnings("unchecked")
  private void answer(final int status, final String body) throws Exception {
    final HttpResponse<String> response = mock(HttpResponse.class);
    when(response.statusCode()).thenReturn(status);
    when(response.body()).thenReturn(body);
    when(http.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
        .thenReturn(response);
  }

  /** The body of the request sent. */
  private String sent() throws Exception {
    final ArgumentCaptor<HttpRequest> request = ArgumentCaptor.forClass(HttpRequest.class);
    verify(http, org.mockito.Mockito.atLeastOnce()).send(request.capture(), any());
    final HttpRequest r = request.getValue();
    assertEquals("http://host:8090/embed", r.uri().toString());
    final StringBuilder out = new StringBuilder();
    r.bodyPublisher()
        .orElseThrow()
        .subscribe(
            new Flow.Subscriber<ByteBuffer>() {
              @Override
              public void onSubscribe(final Flow.Subscription s) {
                s.request(Long.MAX_VALUE);
              }

              @Override
              public void onNext(final ByteBuffer item) {
                out.append(StandardCharsets.UTF_8.decode(item));
              }

              @Override
              public void onError(final Throwable t) {}

              @Override
              public void onComplete() {}
            });
    return out.toString();
  }

  @Test
  @DisplayName("embedAll posts the inputs and reads one vector per input")
  void embedAll() throws Exception {
    answer(200, "[[0.5, 1], [2, -1.5]]");
    final List<float[]> vectors = embedder.embedAll(List.of("a", "b"));
    assertArrayEquals(new float[] {0.5f, 1f}, vectors.get(0));
    assertArrayEquals(new float[] {2f, -1.5f}, vectors.get(1));
    assertEquals("{\"inputs\":[\"a\",\"b\"],\"normalize\":true,\"truncate\":true}", sent());
  }

  @Test
  @DisplayName("a question gets the query prefix; no inputs means no call")
  void query() throws Exception {
    answer(200, "[[1, 2, 3]]");
    assertArrayEquals(new float[] {1f, 2f, 3f}, embedder.embedQuery("where?"));
    assertTrue(sent().contains("\"inputs\":[\"Q: where?\"]"));
    assertTrue(embedder.embedAll(List.of()).isEmpty());
    final TeiEmbedder bare = new TeiEmbedder("http://host:8090", null, Duration.ofSeconds(1), http);
    bare.embedQuery("x");
    assertTrue(sent().contains("\"inputs\":[\"x\"]"));
  }

  @Test
  @DisplayName("dimension is read once from a test embedding")
  void dimension() throws Exception {
    answer(200, "[[1, 2, 3, 4]]");
    assertEquals(4, embedder.dimension());
    assertEquals(4, embedder.dimension());
    verify(http, times(1)).send(any(HttpRequest.class), any());
  }

  @Test
  @DisplayName("errors: HTTP status, bad JSON, wrong count, I/O and interrupts throw")
  void errors() throws Exception {
    answer(404, "no embedding model");
    assertTrue(
        assertThrows(IllegalStateException.class, () -> embedder.embedAll(List.of("a")))
            .getMessage()
            .contains("HTTP 404: no embedding model"));
    answer(200, "not json");
    assertThrows(IllegalStateException.class, () -> embedder.embedAll(List.of("a")));
    answer(200, "[[1]]");
    assertTrue(
        assertThrows(IllegalStateException.class, () -> embedder.embedAll(List.of("a", "b")))
            .getMessage()
            .contains("1 vectors for 2 inputs"));
    answer(200, "{\"x\":1}");
    assertThrows(IllegalStateException.class, () -> embedder.embedAll(List.of("a")));
    when(http.send(any(HttpRequest.class), any())).thenThrow(new IOException("refused"));
    assertThrows(IllegalStateException.class, () -> embedder.embedAll(List.of("a")));
  }

  @Test
  @DisplayName("an interrupt throws and keeps the interrupt flag")
  void interrupted() throws Exception {
    when(http.send(any(HttpRequest.class), any())).thenThrow(new InterruptedException());
    assertThrows(IllegalStateException.class, () -> embedder.embedAll(List.of("a")));
    assertTrue(Thread.interrupted());
  }

  @Test
  @DisplayName("the public constructor builds its own client")
  void publicConstructor() {
    final TeiEmbedder built = new TeiEmbedder("http://127.0.0.1:1", "", Duration.ofMillis(200));
    assertThrows(IllegalStateException.class, () -> built.embedAll(List.of("a")));
  }
}
