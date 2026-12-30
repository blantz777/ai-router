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
package net.blantz.airouter.art;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static net.blantz.airouter.TestNet.LOOPBACK;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import net.blantz.airouter.registry.MediaTurns;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;

@DisplayName("ArtController")
class ArtControllerTest {

  private static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', 1, 2, 3};
  private static final String SLIDE = "{\"kind\":\"slide\",\"prompt\":\" a red barn \"";
  private static final String COVER = "{\"kind\":\"cover\",\"prompt\":\"a red barn\"";

  private final ObjectMapper mapper = new ObjectMapper();
  private final ArtProperties props = new ArtProperties();
  private final ArtSwap swap = mock(ArtSwap.class);
  private final MediaTurns turns = mock(MediaTurns.class);
  private final ArtController controller =
      new ArtController(props, new ArtServer(props), swap, turns);

  private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
  private final Logger logger = (Logger) LoggerFactory.getLogger(ArtController.class);
  private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
  private Level level;
  private WireMockServer wireMock;

  @BeforeEach
  void setUp() throws Exception {
    Metrics.addRegistry(meters);
    level = logger.getLevel();
    logger.setLevel(Level.INFO);
    logs.start();
    logger.addAppender(logs);
    wireMock =
        new WireMockServer(WireMockConfiguration.options().dynamicPort().bindAddress(LOOPBACK));
    wireMock.start();
    wireMock.stubFor(post("/generate").willReturn(aResponse().withStatus(200).withBody(PNG)));
    props.setUrl("http://" + LOOPBACK + ":" + wireMock.port());
    props.setTimeout(Duration.ofSeconds(5));
    when(turns.begin(any(), any())).thenReturn(true);
  }

  @AfterEach
  void tearDown() throws Exception {
    wireMock.stop();
    logger.detachAppender(logs);
    logger.setLevel(level);
    Metrics.removeRegistry(meters);
  }

  private double counted(final String result) {
    return meters.counter("airouter.art", "result", result).count();
  }

  private ResponseEntity<?> make(final String json) throws IOException {
    return controller.art(mapper.readTree(json));
  }

  /** What the art server was asked for, once. */
  private JsonNode sent() throws IOException {
    final var requests = wireMock.findAll(postRequestedFor(urlEqualTo("/generate")));
    assertEquals(1, requests.size());
    wireMock.resetRequests();
    return mapper.readTree(requests.get(0).getBodyAsString());
  }

  private void assertNothingSent() {
    wireMock.verify(0, anyRequestedFor(anyUrl()));
  }

  private static void assertError(
      final int status, final String message, final ResponseEntity<?> res) {
    assertEquals(status, res.getStatusCode().value());
    assertEquals(Map.of("error", message), res.getBody());
  }

  @Test
  @DisplayName("makes the picture as asked and answers its PNG")
  void makesAPicture() throws Exception {
    final ResponseEntity<?> res = make(COVER + ",\"width\":768,\"height\":512,\"seed\":7}");

    assertEquals(200, res.getStatusCode().value());
    assertEquals("image/png", res.getHeaders().getContentType().toString());
    assertArrayEquals(PNG, (byte[]) res.getBody());
    assertEquals(
        mapper.readTree(
            "{\"kind\":\"cover\",\"prompt\":\"a red barn\","
                + "\"width\":768,\"height\":512,\"seed\":7}"),
        sent());
    assertEquals(1.0, counted("ok"));
  }

  @Test
  @DisplayName("logs the picture's kind, size, time in ms and bytes")
  void logsThePicture() throws Exception {
    make(SLIDE + ",\"width\":640,\"height\":368}");

    final ILoggingEvent made =
        logs.list.stream()
            .filter(e -> e.getMessage().startsWith("Art: {} {}x{}"))
            .findFirst()
            .orElseThrow();
    assertEquals("slide", made.getArgumentArray()[0]);
    assertEquals(640, made.getArgumentArray()[1]);
    assertEquals(368, made.getArgumentArray()[2]);
    final long ms = (Long) made.getArgumentArray()[3];
    assertTrue(ms >= 0 && ms <= 10_000, "elapsed ms, was " + ms);
    assertEquals(PNG.length, made.getArgumentArray()[4]);
  }

  @Test
  @DisplayName("a slide without a size is 1280x720, with the prompt stripped")
  void slideDefaults() throws Exception {
    assertEquals(200, make(SLIDE + ",\"seed\":3}").getStatusCode().value());
    assertEquals(
        mapper.readTree(
            "{\"kind\":\"slide\",\"prompt\":\"a red barn\","
                + "\"width\":1280,\"height\":720,\"seed\":3}"),
        sent());
  }

  @Test
  @DisplayName("a cover without a size is 1024x1024")
  void coverDefaults() throws Exception {
    assertEquals(200, make(COVER + ",\"seed\":3}").getStatusCode().value());
    final JsonNode cover = sent();
    assertEquals("cover", cover.path("kind").asText());
    assertEquals(1024, cover.path("width").asInt());
    assertEquals(1024, cover.path("height").asInt());
  }

  @Test
  @DisplayName("the default sizes are the configured ones, each side by kind")
  void configuredDefaults() throws Exception {
    props.setSlideWidth(640);
    props.setSlideHeight(368);
    props.setCoverWidth(512);
    props.setCoverHeight(768);

    make(SLIDE + "}");
    final JsonNode slide = sent();
    assertEquals(640, slide.path("width").asInt());
    assertEquals(368, slide.path("height").asInt());

    make(COVER + "}");
    final JsonNode cover = sent();
    assertEquals(512, cover.path("width").asInt());
    assertEquals(768, cover.path("height").asInt());

    // One side given: the other one is still the kind's default.
    make(COVER + ",\"width\":256}");
    final JsonNode narrow = sent();
    assertEquals(256, narrow.path("width").asInt());
    assertEquals(768, narrow.path("height").asInt());
    make(SLIDE + ",\"height\":256}");
    final JsonNode low = sent();
    assertEquals(640, low.path("width").asInt());
    assertEquals(256, low.path("height").asInt());
  }

  @Test
  @DisplayName("the seed is passed on, zero included; without one it is random and not negative")
  void seeds() throws Exception {
    make(SLIDE + ",\"seed\":0}");
    assertEquals(0, sent().path("seed").asInt(-1));
    make(SLIDE + ",\"seed\":2147483647}");
    assertEquals(Integer.MAX_VALUE, sent().path("seed").asInt(-1));

    final java.util.Set<Integer> random = new java.util.HashSet<>();
    for (int i = 0; i < 4; i++) {
      make(SLIDE + "}");
      final JsonNode seed = sent().path("seed");
      assertTrue(seed.isInt(), "an int seed is sent");
      assertTrue(seed.asInt() >= 0, "not negative: " + seed);
      random.add(seed.asInt());
    }
    assertTrue(random.size() > 1, "seeds differ: " + random);
  }

  @Test
  @DisplayName("400 for a kind that isn't slide, cover or poster")
  void badKind() throws Exception {
    final String why = "kind is slide, cover or poster";
    assertError(400, why, make("{\"prompt\":\"a red barn\"}"));
    assertError(400, why, make("{\"kind\":\"banner\",\"prompt\":\"a red barn\"}"));
    assertError(400, why, make("{\"kind\":\"Slide\",\"prompt\":\"a red barn\"}"));
    assertNothingSent();
  }

  @Test
  @DisplayName("a poster is painted from its photo, 832x1216 without a size")
  void poster() throws Exception {
    final String poster = "{\"kind\":\"poster\",\"prompt\":\"a spy film poster\"";
    assertEquals(200, make(poster + ",\"image\":\"QUJD\",\"seed\":3}").getStatusCode().value());
    assertEquals(
        mapper.readTree(poster + ",\"width\":832,\"height\":1216,\"seed\":3,\"image\":\"QUJD\"}"),
        sent());

    props.setPosterWidth(512);
    props.setPosterHeight(768);
    assertEquals(200, make(poster + ",\"image\":\"QUJD\"}").getStatusCode().value());
    final JsonNode sized = sent();
    assertEquals(512, sized.path("width").asInt());
    assertEquals(768, sized.path("height").asInt());
  }

  @Test
  @DisplayName(
      "400 for a poster without a photo or with one over the limit; one at the limit is made")
  void posterPhoto() throws Exception {
    final String poster = "{\"kind\":\"poster\",\"prompt\":\"a spy film poster\"";
    assertError(400, "image is required for a poster", make(poster + "}"));
    props.setMaxImageChars(4);
    assertError(400, "image is too large", make(poster + ",\"image\":\"QUJDR\"}"));
    assertNothingSent();
    assertEquals(200, make(poster + ",\"image\":\"QUJD\"}").getStatusCode().value());
    // A slide or cover takes no photo: one sent along is left out.
    wireMock.resetRequests();
    assertEquals(200, make(COVER + ",\"image\":\"QUJDRUZH\"}").getStatusCode().value());
    assertEquals(false, sent().has("image"));
  }

  @Test
  @DisplayName("400 without a prompt, or with one over the limit; one at the limit is made")
  void badPrompt() throws Exception {
    props.setMaxPromptChars(10);
    assertError(400, "prompt is required", make("{\"kind\":\"slide\"}"));
    assertError(400, "prompt is required", make("{\"kind\":\"cover\",\"prompt\":\"  \"}"));
    assertError(
        400,
        "prompt is longer than 10 characters",
        make("{\"kind\":\"slide\",\"prompt\":\"a red barn!\"}"));
    assertNothingSent();

    // " a red barn " is ten characters once stripped.
    assertEquals(200, make(SLIDE + "}").getStatusCode().value());
    assertEquals("a red barn", sent().path("prompt").asText());
  }

  @Test
  @DisplayName("the prompt limit is 2000 characters unless configured")
  void promptLimit() throws Exception {
    final String atLimit = "x".repeat(2000);
    assertEquals(
        200, make("{\"kind\":\"slide\",\"prompt\":\"" + atLimit + "\"}").getStatusCode().value());
    assertError(
        400,
        "prompt is longer than 2000 characters",
        make("{\"kind\":\"slide\",\"prompt\":\"" + atLimit + "x\"}"));
    wireMock.verify(1, postRequestedFor(urlEqualTo("/generate")));
  }

  @Test
  @DisplayName("400 for a width or height that isn't a multiple of 16 from 256 to 1536")
  void badSizes() throws Exception {
    final String width = "width is a multiple of 16 from 256 to 1536";
    final String height = "height is a multiple of 16 from 256 to 1536";
    for (final int bad : new int[] {0, -256, 240, 255, 257, 1000, 1537, 1552, 4096}) {
      assertError(400, width, make(SLIDE + ",\"width\":" + bad + "}"));
      assertError(400, height, make(COVER + ",\"height\":" + bad + "}"));
    }
    // Both wrong: the width is named.
    assertError(400, width, make(SLIDE + ",\"width\":100,\"height\":100}"));
    assertNothingSent();

    for (final int good : new int[] {256, 272, 1536}) {
      assertEquals(200, make(SLIDE + ",\"width\":" + good + "}").getStatusCode().value());
      assertEquals(good, sent().path("width").asInt());
      assertEquals(200, make(COVER + ",\"height\":" + good + "}").getStatusCode().value());
      assertEquals(good, sent().path("height").asInt());
    }
  }

  @Test
  @DisplayName("400 for a configured default size the server wouldn't take")
  void badDefaultSize() throws Exception {
    props.setCoverHeight(2048);
    assertError(400, "height is a multiple of 16 from 256 to 1536", make(COVER + "}"));
    assertNothingSent();
  }

  @Test
  @DisplayName("503 when art is off, without calling the server; a bad request is still a 400")
  void off() throws Exception {
    props.setUrl(" ");
    assertError(503, "art is off", make(SLIDE + "}"));
    assertError(400, "prompt is required", make("{\"kind\":\"slide\"}"));
    assertNothingSent();
    assertEquals(0.0, counted("ok"));
  }

  @Test
  @DisplayName("503 when the server fails, answers nothing, is unreachable or the wait is cut")
  void failures() throws Exception {
    wireMock.stubFor(post("/generate").willReturn(aResponse().withStatus(500)));
    assertError(503, "art failed", make(SLIDE + "}"));
    assertEquals(1.0, counted("http_500"));

    wireMock.stubFor(post("/generate").willReturn(aResponse().withStatus(200)));
    assertError(503, "art failed", make(SLIDE + "}"));
    assertEquals(1.0, counted("no_image"));

    wireMock.stubFor(post("/generate").willReturn(aResponse().withStatus(200).withBody(PNG)));
    Thread.currentThread().interrupt();
    assertError(503, "art failed", make(SLIDE + "}"));
    assertTrue(Thread.interrupted(), "the interrupt is kept");
    assertEquals(1.0, counted("interrupted"));

    wireMock.stop();
    assertError(503, "art failed", make(SLIDE + "}"));
    assertEquals(1.0, counted("unreachable"));

    assertEquals(1.0, counted("http_500"));
    assertEquals(1.0, counted("no_image"));
    assertEquals(1.0, counted("interrupted"));
    assertEquals(0.0, counted("ok"));
  }

  @Test
  @DisplayName("503, counted unreachable, when the picture outlasts the timeout")
  void timeout() throws Exception {
    wireMock.stubFor(
        post("/generate")
            .willReturn(aResponse().withStatus(200).withBody(PNG).withFixedDelay(3000)));
    props.setTimeout(Duration.ofMillis(200));
    assertError(503, "art failed", make(SLIDE + "}"));
    assertEquals(1.0, counted("unreachable"));
  }

  @Test
  @DisplayName("room is made before a picture and given back after it, painted or not")
  void makesRoom() throws Exception {
    make(SLIDE + "}");
    final org.mockito.InOrder order = inOrder(swap);
    order.verify(swap).begin();
    order.verify(swap).end();
    wireMock.verify(1, postRequestedFor(urlEqualTo("/generate")));

    wireMock.stubFor(post("/generate").willReturn(aResponse().withStatus(500)));
    make(COVER + "}");
    verify(swap, times(2)).begin();
    verify(swap, times(2)).end();
  }

  @Test
  @DisplayName("no room is made for a request that isn't painted")
  void noRoomForABadRequest() throws Exception {
    make("{\"kind\":\"poster\",\"prompt\":\"x\"}");
    props.setUrl("");
    make(SLIDE + "}");
    verifyNoInteractions(swap);
  }

  @Test
  @DisplayName("takes its turn before making room, and gives it back when done")
  void takesItsTurn() throws Exception {
    make(SLIDE + "}");
    final org.mockito.InOrder order = inOrder(turns, swap);
    order.verify(turns).begin(MediaTurns.Kind.PICTURE, props.getTimeout());
    order.verify(swap).begin();
    order.verify(swap).end();
    order.verify(turns).end(MediaTurns.Kind.PICTURE);
  }

  @Test
  @DisplayName("says how its server gives its memory back")
  void registersItsUnload() {
    verify(turns).register(eq(MediaTurns.Kind.PICTURE), any());
  }

  @Test
  @DisplayName("503, counted busy, when the machine is still making songs; no room is made")
  void noTurn() throws Exception {
    when(turns.begin(any(), any())).thenReturn(false);
    assertError(503, "art failed", make(SLIDE + "}"));
    assertEquals(1.0, counted("busy"));
    verifyNoInteractions(swap);
    verify(turns, never()).end(any());
  }

  @Test
  @DisplayName("503, counted interrupted, when interrupted while waiting for its turn")
  void interruptedWaitingForItsTurn() throws Exception {
    when(turns.begin(any(), any())).thenThrow(new InterruptedException("stop"));
    assertError(503, "art failed", make(SLIDE + "}"));
    assertTrue(Thread.interrupted());
    assertEquals(1.0, counted("interrupted"));
    verifyNoInteractions(swap);
  }

  @Test
  @DisplayName("gives its turn back when no room could be made")
  void turnGivenBackWithoutRoom() throws Exception {
    org.mockito.Mockito.doThrow(
            new net.blantz.airouter.gate.NodeBusyException(
                "n", "m", 1, java.time.Duration.ofMinutes(10)))
        .when(swap)
        .begin();
    make(SLIDE + "}");
    verify(turns).end(MediaTurns.Kind.PICTURE);
  }

  @Test
  @DisplayName("gives its turn back when interrupted while room is made")
  void turnGivenBackWhenInterrupted() throws Exception {
    org.mockito.Mockito.doThrow(new InterruptedException("stop")).when(swap).begin();
    make(SLIDE + "}");
    assertTrue(Thread.interrupted());
    verify(turns).end(MediaTurns.Kind.PICTURE);
  }

  @Test
  @DisplayName("503, counted busy, when no room could be made; nothing is sent and nothing ended")
  void noRoom() throws Exception {
    org.mockito.Mockito.doThrow(
            new net.blantz.airouter.gate.NodeBusyException(
                "n", "m", 1, java.time.Duration.ofMinutes(10)))
        .when(swap)
        .begin();
    assertError(503, "art failed", make(SLIDE + "}"));
    assertEquals(1.0, counted("busy"));
    verify(swap, org.mockito.Mockito.never()).end();

    org.mockito.Mockito.doThrow(new InterruptedException("x")).when(swap).begin();
    assertError(503, "art failed", make(SLIDE + "}"));
    assertTrue(Thread.interrupted(), "the interrupt is kept");
    assertEquals(1.0, counted("interrupted"));
    verify(swap, org.mockito.Mockito.never()).end();
  }
}
