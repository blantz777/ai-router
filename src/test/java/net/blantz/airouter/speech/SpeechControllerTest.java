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
package net.blantz.airouter.speech;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static net.blantz.airouter.TestNet.LOOPBACK;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.blantz.airouter.config.LogCapture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.ResponseEntity;

@DisplayName("SpeechController")
class SpeechControllerTest {

  private static final byte[] WAV = {'R', 'I', 'F', 'F', 1, 2, 3};

  private final ObjectMapper mapper = new ObjectMapper();
  private WireMockServer wireMock;
  private SpeechProperties props;
  private SpeechController controller;
  private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

  private double count(final String result) {
    final Counter c = meters.find("airouter.tts").tag("result", result).counter();
    return c == null ? 0 : c.count();
  }

  @BeforeEach
  void setUp() {
    Metrics.addRegistry(meters);
    wireMock =
        new WireMockServer(WireMockConfiguration.options().dynamicPort().bindAddress(LOOPBACK));
    wireMock.start();
    props = new SpeechProperties();
    props.setUrl("http://" + LOOPBACK + ":" + wireMock.port());
    props.setModel("qwen3-tts-base");
    props.setMaxInputChars(50);
    props.setTimeout(Duration.ofSeconds(5));
    final SpeechProperties.Voice spock = new SpeechProperties.Voice();
    spock.setRefAudio("/voices/spock.wav");
    spock.setRefText("Fascinating.");
    final SpeechProperties.Voice other = new SpeechProperties.Voice();
    other.setRefAudio("/voices/other.wav");
    other.setRefText("Hello.");
    props.setVoices(new java.util.LinkedHashMap<>(Map.of("spock", spock, "other", other)));
    controller = new SpeechController(props);
  }

  @AfterEach
  void tearDown() {
    Metrics.removeRegistry(meters);
    wireMock.stop();
  }

  private ResponseEntity<?> speak(final String json) throws IOException {
    return controller.speech(mapper.readTree(json));
  }

  @Test
  @DisplayName("speaks the input in the default voice and answers WAV")
  void speaksInTheDefaultVoice() throws IOException {
    wireMock.stubFor(
        post("/v1/audio/speech").willReturn(aResponse().withStatus(200).withBody(WAV)));

    final ResponseEntity<?> res =
        speak("{\"model\":\"tts-1\",\"input\":\"  Four nodes are idle. \",\"voice\":\"alloy\"}");

    assertEquals(200, res.getStatusCode().value());
    assertEquals("audio/wav", res.getHeaders().getContentType().toString());
    assertArrayEquals(WAV, (byte[]) res.getBody());
    wireMock.verify(
        postRequestedFor(urlEqualTo("/v1/audio/speech"))
            .withRequestBody(matchingJsonPath("$.model", equalTo("qwen3-tts-base")))
            .withRequestBody(matchingJsonPath("$.input", equalTo("Four nodes are idle.")))
            .withRequestBody(matchingJsonPath("$.ref_audio", equalTo("/voices/spock.wav")))
            .withRequestBody(matchingJsonPath("$.ref_text", equalTo("Fascinating.")))
            .withRequestBody(matchingJsonPath("$.response_format", equalTo("wav")))
            // No h2c upgrade: uvicorn refuses a body that comes with one.
            .withoutHeader("Upgrade"));
  }

  @Test
  @DisplayName("uses a configured voice the request names")
  void usesANamedVoice() throws IOException {
    wireMock.stubFor(
        post("/v1/audio/speech").willReturn(aResponse().withStatus(200).withBody(WAV)));

    assertEquals(200, speak("{\"input\":\"Hi\",\"voice\":\"other\"}").getStatusCode().value());
    wireMock.verify(
        postRequestedFor(urlEqualTo("/v1/audio/speech"))
            .withRequestBody(matchingJsonPath("$.ref_audio", equalTo("/voices/other.wav"))));
  }

  @Test
  @DisplayName("refuses no input and input over the limit, without calling the server")
  void refusesBadInput() throws IOException {
    assertEquals(400, speak("{}").getStatusCode().value());
    assertEquals(400, speak("{\"input\":\"   \"}").getStatusCode().value());
    final ResponseEntity<?> tooLong = speak("{\"input\":\"" + "x".repeat(51) + "\"}");
    assertEquals(400, tooLong.getStatusCode().value());
    assertEquals(Map.of("error", "input is longer than 50 characters"), tooLong.getBody());
    wireMock.verify(0, postRequestedFor(anyUrl()));
  }

  @Test
  @DisplayName("input exactly at the limit is spoken; counted ok and logged with its time in ms")
  void inputExactlyAtTheLimitIsSpokenCountedAndTimed() throws IOException {
    wireMock.stubFor(
        post("/v1/audio/speech").willReturn(aResponse().withStatus(200).withBody(WAV)));

    try (LogCapture log = new LogCapture(SpeechController.class)) {
      assertEquals(200, speak("{\"input\":\"" + "x".repeat(50) + "\"}").getStatusCode().value());

      assertEquals(1, count("ok"));
      final Matcher spoken =
          log.lines().stream()
              .map(Pattern.compile("TTS: 50 chars in voice spock, (\\d+) ms, 7 bytes")::matcher)
              .filter(Matcher::matches)
              .findFirst()
              .orElseThrow(() -> new AssertionError(log.lines().toString()));
      // Milliseconds, not the nanoseconds it is measured in: a local stub answers within seconds.
      final long millis = Long.parseLong(spoken.group(1));
      assertTrue(millis >= 0 && millis <= 10_000, spoken.group());
    }
  }

  @Test
  @DisplayName("is off with no URL or no voice")
  void offWithoutUrlOrVoice() throws IOException {
    props.setDefaultVoice("missing");
    assertEquals(Map.of("error", "no voice configured"), speak("{\"input\":\"Hi\"}").getBody());
    props.setUrl(" ");
    final ResponseEntity<?> off = speak("{\"input\":\"Hi\"}");
    assertEquals(503, off.getStatusCode().value());
    assertEquals(Map.of("error", "TTS is off"), off.getBody());
  }

  @Test
  @DisplayName("answers 503 when the server fails or is down, counted by what went wrong")
  void failsWhenTheServerDoes() throws IOException {
    wireMock.stubFor(post("/v1/audio/speech").willReturn(aResponse().withStatus(502)));
    assertEquals(503, speak("{\"input\":\"Hi\"}").getStatusCode().value());
    assertEquals(1, count("http_502"));
    assertEquals(0, count("ok"));

    wireMock.stop();
    final ResponseEntity<?> down = speak("{\"input\":\"Hi\"}");
    assertEquals(503, down.getStatusCode().value());
    assertEquals(Map.of("error", "TTS failed"), down.getBody());
  }

  @Test
  @DisplayName("keeps the thread's interrupt when interrupted")
  void interrupted() throws Exception {
    final HttpClient http = Mockito.mock(HttpClient.class);
    Mockito.when(http.send(Mockito.any(), Mockito.any())).thenThrow(new InterruptedException());
    final SpeechController c = new SpeechController(props, http);

    assertEquals(503, c.speech(mapper.readTree("{\"input\":\"Hi\"}")).getStatusCode().value());
    assertTrue(Thread.interrupted());
  }

  @Test
  @DisplayName("defaults")
  void defaults() {
    final SpeechProperties d = new SpeechProperties();
    assertEquals("", d.getUrl());
    assertEquals("spock", d.getDefaultVoice());
    assertEquals(1500, d.getMaxInputChars());
    assertEquals(Duration.ofSeconds(120), d.getTimeout());
    assertTrue(d.getVoices().isEmpty());
  }
}
