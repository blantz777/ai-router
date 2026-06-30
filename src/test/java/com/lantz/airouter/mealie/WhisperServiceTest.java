package com.lantz.airouter.mealie;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.junit.jupiter.api.Assertions.*;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("WhisperService")
class WhisperServiceTest {

  private WireMockServer wireMock;
  private WhisperService service;

  @BeforeEach
  void setUp() {
    wireMock = new WireMockServer(WireMockConfiguration.options().dynamicPort());
    wireMock.start();

    MealieProperties props = new MealieProperties();
    props.setWhisperBaseUrl("http://localhost:" + wireMock.port());

    service = new WhisperService(props);
  }

  @AfterEach
  void tearDown() {
    wireMock.stop();
  }

  @Test
  @DisplayName("transcribe success returns trimmed transcript text")
  void transcribeSuccess() throws Exception {
    wireMock.stubFor(
        post(urlPathEqualTo("/asr"))
            .willReturn(aResponse().withStatus(200).withBody("  mix flour and water  \n")));

    String transcript = service.transcribe(new byte[] {1, 2, 3}, "video.mp4");
    assertEquals("mix flour and water", transcript);
  }

  @Test
  @DisplayName("transcribe non-2xx throws RuntimeException")
  void transcribeNon2xx() {
    wireMock.stubFor(
        post(urlPathEqualTo("/asr")).willReturn(aResponse().withStatus(500).withBody("oops")));

    assertThrows(
        RuntimeException.class, () -> service.transcribe(new byte[] {1, 2, 3}, "video.mp4"));
  }
}
