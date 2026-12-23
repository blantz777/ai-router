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
package net.blantz.airouter.gate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.langchain4j.http.client.HttpClient;
import dev.langchain4j.http.client.HttpClientBuilder;
import dev.langchain4j.http.client.HttpMethod;
import dev.langchain4j.http.client.HttpRequest;
import dev.langchain4j.http.client.SuccessfulHttpResponse;
import dev.langchain4j.http.client.sse.ServerSentEvent;
import dev.langchain4j.http.client.sse.ServerSentEventContext;
import dev.langchain4j.http.client.sse.ServerSentEventListener;
import dev.langchain4j.http.client.sse.ServerSentEventParser;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("GatedHttpClient")
class GatedHttpClientTest {

  private static final String URL = "http://10.0.1.246:11434/api/chat";

  private final NodeGates gates = new NodeGates(NodeGatesTest.properties(), null);
  private final NodeGate gate = gates.gate("ultra64").orElseThrow();

  private static HttpRequest request(final String body) {
    return HttpRequest.builder().method(HttpMethod.POST).url(URL).body(body).build();
  }

  private static SuccessfulHttpResponse ok() {
    return SuccessfulHttpResponse.builder().statusCode(200).body("{}").build();
  }

  /** A delegate that records what it saw and keeps the streaming listener. */
  private final class Fake implements HttpClient {
    final AtomicInteger activeDuringCall = new AtomicInteger(-1);
    final AtomicReference<ServerSentEventListener> listener = new AtomicReference<>();
    RuntimeException failWith;

    @Override
    public SuccessfulHttpResponse execute(final HttpRequest request) {
      activeDuringCall.set(gate.active("coder:1"));
      return ok();
    }

    @Override
    public void execute(
        final HttpRequest request,
        final ServerSentEventParser parser,
        final ServerSentEventListener l) {
      if (failWith != null) throw failWith;
      activeDuringCall.set(gate.active("coder:1"));
      listener.set(l);
    }
  }

  @Test
  @DisplayName("a blocking call holds a slot for the body's model while it runs")
  void blockingCall() {
    final Fake fake = new Fake();
    final GatedHttpClient client = new GatedHttpClient(fake, gates, Priority.INTERACTIVE);
    assertEquals(200, client.execute(request("{\"model\":\"coder:1\"}")).statusCode());
    assertEquals(1, fake.activeDuringCall.get());
    assertEquals(0, gate.active("coder:1"));
  }

  @Test
  @DisplayName("a stream holds its slot until it closes, and passes every event on")
  void streamUntilClose() {
    final Fake fake = new Fake();
    final GatedHttpClient client = new GatedHttpClient(fake, gates, Priority.BACKGROUND);
    final List<String> seen = new ArrayList<>();
    client.execute(
        request("{\"model\":\"coder:1\"}"),
        null,
        new ServerSentEventListener() {
          @Override
          public void onOpen(final SuccessfulHttpResponse response) {
            seen.add("open");
          }

          @Override
          public void onEvent(final ServerSentEvent event, final ServerSentEventContext context) {
            seen.add("event+context");
          }

          @Override
          public void onEvent(final ServerSentEvent event) {
            seen.add("event");
          }

          @Override
          public void onError(final Throwable error) {
            seen.add("error");
          }

          @Override
          public void onClose() {
            seen.add("close");
          }
        });
    assertEquals(1, gate.active("coder:1"));
    final ServerSentEventListener l = fake.listener.get();
    l.onOpen(ok());
    l.onEvent(new ServerSentEvent("e", "d"));
    l.onEvent(new ServerSentEvent("e", "d"), null);
    assertEquals(1, gate.active("coder:1"));
    l.onClose();
    assertEquals(0, gate.active("coder:1"));
    l.onError(new IllegalStateException("late"));
    assertEquals(0, gate.active("coder:1"));
    assertEquals(List.of("open", "event", "event+context", "close", "error"), seen);
  }

  @Test
  @DisplayName("a stream that fails frees its slot")
  void streamError() {
    final Fake fake = new Fake();
    new GatedHttpClient(fake, gates, Priority.INTERACTIVE)
        .execute(
            request("{\"model\":\"coder:1\"}"),
            null,
            new ServerSentEventListener() {
              @Override
              public void onError(final Throwable error) {
                // nothing
              }
            });
    fake.listener.get().onError(new IllegalStateException("boom"));
    assertEquals(0, gate.active("coder:1"));
  }

  @Test
  @DisplayName("a stream that fails to start frees its slot and rethrows")
  void streamStartFails() {
    final Fake fake = new Fake();
    fake.failWith = new IllegalStateException("refused");
    final GatedHttpClient client = new GatedHttpClient(fake, gates, Priority.INTERACTIVE);
    final HttpRequest req = request("{\"model\":\"coder:1\"}");
    assertSame(
        fake.failWith,
        assertThrows(IllegalStateException.class, () -> client.execute(req, null, null)));
    assertEquals(0, gate.active("coder:1"));
  }

  @Test
  @DisplayName("interrupted while waiting: IllegalStateException, interrupt kept")
  void interrupted() throws Exception {
    final GatedHttpClient client = new GatedHttpClient(new Fake(), gates, Priority.INTERACTIVE);
    try (NodeGate.Permit a = gate.acquire("coder:1", Priority.INTERACTIVE);
        NodeGate.Permit b = gate.acquire("coder:1", Priority.INTERACTIVE)) {
      Thread.currentThread().interrupt();
      final HttpRequest req = request("{\"model\":\"coder:1\"}");
      assertThrows(IllegalStateException.class, () -> client.execute(req));
      assertTrue(Thread.interrupted());
    }
  }

  @Test
  @DisplayName("the model comes from the JSON body")
  void model() {
    assertEquals("m:1", GatedHttpClient.model("{\"model\":\"m:1\"}"));
    assertNull(GatedHttpClient.model("{\"messages\":[]}"));
    assertNull(GatedHttpClient.model("not json"));
    assertNull(GatedHttpClient.model(""));
    assertNull(GatedHttpClient.model(null));
  }

  @Test
  @DisplayName("the builder passes timeouts on and builds a gated client")
  void builder() {
    final HttpClientBuilder builder = GatedHttpClient.builder(gates, Priority.INTERACTIVE);
    assertSame(builder, builder.connectTimeout(Duration.ofSeconds(3)));
    assertSame(builder, builder.readTimeout(Duration.ofSeconds(7)));
    assertEquals(Duration.ofSeconds(3), builder.connectTimeout());
    assertEquals(Duration.ofSeconds(7), builder.readTimeout());
    assertInstanceOf(GatedHttpClient.class, builder.build());
  }
}
