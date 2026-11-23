package com.lantz.airouter.speech;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static com.lantz.airouter.TestNet.LOOPBACK;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import java.io.IOException;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Map;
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

  @BeforeEach
  void setUp() {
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
  @DisplayName("answers 503 when the server fails or is down")
  void failsWhenTheServerDoes() throws IOException {
    wireMock.stubFor(post("/v1/audio/speech").willReturn(aResponse().withStatus(500)));
    assertEquals(503, speak("{\"input\":\"Hi\"}").getStatusCode().value());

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
