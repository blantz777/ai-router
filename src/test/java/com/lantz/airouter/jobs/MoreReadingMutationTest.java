package com.lantz.airouter.jobs;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.lantz.airouter.TestNet.LOOPBACK;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import java.util.Set;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("MoreReading (edges)")
class MoreReadingMutationTest {

  private static final String RESULT =
      "{\"results\":[{\"url\":\"https://wiki.org/x\",\"title\":\"Wiki\"}]}";
  private static WireMockServer searx;

  @BeforeAll
  static void start() {
    searx = new WireMockServer(WireMockConfiguration.options().dynamicPort().bindAddress(LOOPBACK));
    searx.start();
  }

  @AfterAll
  static void stop() {
    searx.stop();
  }

  @BeforeEach
  void reset() {
    searx.resetAll();
  }

  private MoreReading reading() {
    return new MoreReading("http://" + LOOPBACK + ":" + searx.port());
  }

  private static void answer(final int status, final String body) {
    searx.stubFor(
        get(urlPathEqualTo("/search")).willReturn(aResponse().withStatus(status).withBody(body)));
  }

  @Test
  @DisplayName("a blank query doesn't search")
  void blankQuery() {
    answer(200, RESULT);
    assertTrue(reading().find(" ", Set.of()).isEmpty());
    searx.verify(0, getRequestedFor(urlPathEqualTo("/search")));
  }

  @Test
  @DisplayName("an error status is no link, whatever its body")
  void errorStatus() {
    answer(503, RESULT);
    assertTrue(reading().find("q", Set.of()).isEmpty());
  }

  @Test
  @DisplayName("an http URL without a host is skipped")
  void noHost() {
    answer(
        200,
        "{\"results\":[{\"url\":\"http:opaque\",\"title\":\"x\"},"
            + "{\"url\":\"https://wiki.org/x\",\"title\":\"Wiki\"}]}");
    assertEquals("https://wiki.org/x", reading().find("q", Set.of()).orElseThrow().url());
  }

  @Test
  @DisplayName("an interrupt is kept")
  void interrupt() {
    answer(200, RESULT);
    Thread.currentThread().interrupt();
    try {
      assertTrue(reading().find("q", Set.of()).isEmpty());
      assertTrue(Thread.currentThread().isInterrupted());
    } finally {
      Thread.interrupted();
    }
  }

  @Test
  @DisplayName("a host without www is kept whole")
  void hostWithoutWww() {
    assertEquals("wiki.org", MoreReading.host("https://wiki.org/x"));
  }
}
