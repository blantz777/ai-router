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

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import java.io.IOException;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("ArtServer")
class ArtServerTest {

  private static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', 1, 2, 3};

  private WireMockServer wireMock;
  private ArtProperties props;
  private ArtServer server;

  @BeforeEach
  void setUp() {
    wireMock =
        new WireMockServer(WireMockConfiguration.options().dynamicPort().bindAddress(LOOPBACK));
    wireMock.start();
    props = new ArtProperties();
    props.setUrl("http://" + LOOPBACK + ":" + wireMock.port());
    props.setTimeout(Duration.ofSeconds(5));
    server = new ArtServer(props);
  }

  @AfterEach
  void tearDown() {
    wireMock.stop();
  }

  private byte[] paint() throws Exception {
    return server.paint("cover", "a red barn at dawn", 1024, 768, 7, "");
  }

  private String reason() {
    return assertThrows(ArtException.class, this::paint).reason();
  }

  @Test
  @DisplayName("posts the picture's kind, prompt, size and seed, and answers the PNG")
  void paints() throws Exception {
    wireMock.stubFor(post("/generate").willReturn(aResponse().withStatus(200).withBody(PNG)));

    assertArrayEquals(PNG, paint());

    wireMock.verify(
        postRequestedFor(urlEqualTo("/generate"))
            .withHeader("Content-Type", equalTo("application/json"))
            .withRequestBody(
                equalToJson(
                    "{\"kind\":\"cover\",\"prompt\":\"a red barn at dawn\","
                        + "\"width\":1024,\"height\":768,\"seed\":7}"))
            // No h2c upgrade: the server speaks HTTP/1.1 only.
            .withoutHeader("Upgrade"));
  }

  @Test
  @DisplayName("a poster's photo goes along as image")
  void paintsFromAPhoto() throws Exception {
    wireMock.stubFor(post("/generate").willReturn(aResponse().withStatus(200).withBody(PNG)));

    assertArrayEquals(PNG, server.paint("poster", "a spy film poster", 832, 1216, 7, "QUJD"));

    wireMock.verify(
        postRequestedFor(urlEqualTo("/generate"))
            .withRequestBody(
                equalToJson(
                    "{\"kind\":\"poster\",\"prompt\":\"a spy film poster\","
                        + "\"width\":832,\"height\":1216,\"seed\":7,\"image\":\"QUJD\"}")));
  }

  @Test
  @DisplayName("an erroring server is an ArtException with its status")
  void errors() {
    wireMock.stubFor(
        post("/generate")
            .willReturn(
                aResponse().withStatus(500).withBody("{\"error\":\"the picture failed\"}")));
    assertEquals("http_500", reason());
    wireMock.stubFor(
        post("/generate")
            .willReturn(aResponse().withStatus(400).withBody("{\"error\":\"kind is unknown\"}")));
    assertEquals("http_400", reason());
    // A status other than 200 is no picture, whatever comes with it.
    wireMock.stubFor(post("/generate").willReturn(aResponse().withStatus(201).withBody(PNG)));
    assertEquals("http_201", reason());
  }

  @Test
  @DisplayName("an empty answer is an ArtException")
  void noImage() {
    wireMock.stubFor(post("/generate").willReturn(aResponse().withStatus(200)));
    assertEquals("no_image", reason());
  }

  @Test
  @DisplayName("a picture that takes longer than the timeout is an IOException")
  void timesOut() {
    wireMock.stubFor(
        post("/generate")
            .willReturn(aResponse().withStatus(200).withBody(PNG).withFixedDelay(3000)));
    props.setTimeout(Duration.ofMillis(200));
    final long start = System.nanoTime();
    assertThrows(HttpTimeoutException.class, this::paint);
    assertTrue(System.nanoTime() - start < 2_500_000_000L, "gives up at the timeout");
  }

  @Test
  @DisplayName("a server that is down is an IOException")
  void down() {
    wireMock.stop();
    assertThrows(IOException.class, this::paint);
  }

  @Test
  @DisplayName("an interrupted wait is an InterruptedException")
  void interrupted() {
    wireMock.stubFor(post("/generate").willReturn(aResponse().withStatus(200).withBody(PNG)));
    Thread.currentThread().interrupt();
    assertThrows(InterruptedException.class, this::paint);
    Thread.interrupted();
  }

  @Test
  @DisplayName("loaded: true with a model in memory, false with none, empty when it doesn't answer")
  void loaded() {
    wireMock.stubFor(get("/health").willReturn(okJson("{\"status\":\"ok\",\"loaded\":\"slide\"}")));
    assertEquals(Optional.of(true), server.loaded());
    wireMock.verify(getRequestedFor(urlEqualTo("/health")).withoutHeader("Upgrade"));
    wireMock.stubFor(get("/health").willReturn(okJson("{\"status\":\"ok\",\"loaded\":null}")));
    assertEquals(Optional.of(false), server.loaded());
    wireMock.stubFor(get("/health").willReturn(okJson("{}")));
    assertEquals(Optional.of(false), server.loaded());
    wireMock.stubFor(
        get("/health").willReturn(aResponse().withStatus(503).withBody("{\"loaded\":\"slide\"}")));
    assertEquals(Optional.empty(), server.loaded());
    wireMock.stubFor(get("/health").willReturn(okJson("not json")));
    assertEquals(Optional.empty(), server.loaded());
    props.setUrl("not a url");
    assertEquals(Optional.empty(), server.loaded());
  }

  @Test
  @DisplayName("loaded: empty when the server is down, and an interrupt is kept")
  void loadedDownOrInterrupted() {
    wireMock.stubFor(get("/health").willReturn(okJson("{\"loaded\":\"cover\"}")));
    Thread.currentThread().interrupt();
    assertEquals(Optional.empty(), server.loaded());
    assertTrue(Thread.interrupted());
    wireMock.stop();
    assertEquals(Optional.empty(), server.loaded());
  }

  @Test
  @DisplayName("unload asks the server to give its memory back, whatever it answers")
  void unload() {
    wireMock.stubFor(post("/unload").willReturn(okJson("{\"unloaded\":true}")));
    server.unload();
    wireMock.verify(1, postRequestedFor(urlEqualTo("/unload")).withoutHeader("Upgrade"));
    wireMock.stubFor(post("/unload").willReturn(aResponse().withStatus(404)));
    server.unload();
    wireMock.verify(2, postRequestedFor(urlEqualTo("/unload")));
    Thread.currentThread().interrupt();
    server.unload();
    assertTrue(Thread.interrupted(), "the interrupt is kept");
    props.setUrl("not a url");
    server.unload();
    wireMock.stop();
    props.setUrl("http://" + LOOPBACK + ":1");
    server.unload();
  }
}
