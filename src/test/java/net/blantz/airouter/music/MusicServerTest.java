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
package net.blantz.airouter.music;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static net.blantz.airouter.TestNet.LOOPBACK;
import static org.junit.jupiter.api.Assertions.*;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.github.tomakehurst.wiremock.stubbing.Scenario;
import java.io.IOException;
import java.time.Duration;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("MusicServer")
class MusicServerTest {

  private static final byte[] MP3 = {'I', 'D', '3', 1, 2, 3};
  private static final String QUEUED = "{\"data\":{\"task_id\":\"t1\",\"status\":\"queued\"}}";
  private static final String DONE =
      "{\"data\":[{\"task_id\":\"t1\",\"status\":1,"
          + "\"result\":\"[{\\\"file\\\":\\\"/v1/audio?path=%2Ftmp%2Fa.mp3\\\"}]\"}]}";

  private WireMockServer wireMock;
  private MusicProperties props;
  private MusicServer server;

  @BeforeEach
  void setUp() {
    wireMock =
        new WireMockServer(WireMockConfiguration.options().dynamicPort().bindAddress(LOOPBACK));
    wireMock.start();
    props = new MusicProperties();
    props.setUrl("http://" + LOOPBACK + ":" + wireMock.port());
    props.setPollInterval(Duration.ofMillis(5));
    props.setCallTimeout(Duration.ofSeconds(5));
    props.setTimeout(Duration.ofSeconds(5));
    props.setReadyTimeout(Duration.ofSeconds(5));
    server = new MusicServer(props);
  }

  @AfterEach
  void tearDown() {
    wireMock.stop();
  }

  private static Song song(final Integer bpm) {
    return new Song("country, female vocal", "[Verse 1]\nHello", 45, bpm, "mp3");
  }

  private void health(final String body) {
    wireMock.stubFor(get("/health").willReturn(okJson(body)));
  }

  @Test
  @DisplayName("loaded() is what /health says, false when it says nothing")
  void loaded() {
    health("{\"data\":{\"models_initialized\":true}}");
    assertEquals(Optional.of(true), server.loaded());
    health("{\"data\":{\"models_initialized\":false}}");
    assertEquals(Optional.of(false), server.loaded());
    health("{}");
    assertEquals(Optional.of(false), server.loaded());
  }

  @Test
  @DisplayName("loaded() is empty when the server errors, talks nonsense, is down or has no URL")
  void loadedUnknown() {
    wireMock.stubFor(get("/health").willReturn(aResponse().withStatus(500)));
    assertEquals(Optional.empty(), server.loaded());
    wireMock.stubFor(get("/health").willReturn(ok("not json {")));
    assertEquals(Optional.empty(), server.loaded());
    wireMock.stop();
    assertEquals(Optional.empty(), server.loaded());
    props.setUrl("");
    assertEquals(Optional.empty(), server.loaded());
  }

  @Test
  @DisplayName("loaded() keeps the interrupt and answers empty")
  void loadedInterrupted() {
    health("{\"data\":{\"models_initialized\":true}}");
    Thread.currentThread().interrupt();
    assertEquals(Optional.empty(), server.loaded());
    assertTrue(Thread.interrupted());
  }

  @Test
  @DisplayName("unload asks the control port for the memory, whatever it answers")
  void unload() {
    server.unload();
    wireMock.verify(0, postRequestedFor(urlEqualTo("/unload")));
    props.setControlUrl(props.getUrl());
    wireMock.stubFor(post("/unload").willReturn(okJson("{\"unloaded\":true}")));
    server.unload();
    wireMock.verify(1, postRequestedFor(urlEqualTo("/unload")).withoutHeader("Upgrade"));
    wireMock.stubFor(post("/unload").willReturn(aResponse().withStatus(409)));
    server.unload();
    wireMock.verify(2, postRequestedFor(urlEqualTo("/unload")));
    Thread.currentThread().interrupt();
    server.unload();
    assertTrue(Thread.interrupted(), "the interrupt is kept");
    props.setControlUrl("not a url");
    server.unload();
    wireMock.stop();
    props.setControlUrl("http://" + LOOPBACK + ":1");
    server.unload();
  }

  @Test
  @DisplayName("awaitReady waits for a restarting server to answer")
  void awaitsReady() throws InterruptedException {
    wireMock.stubFor(
        get("/health")
            .inScenario("restart")
            .whenScenarioStateIs(Scenario.STARTED)
            .willReturn(aResponse().withStatus(503))
            .willSetStateTo("up"));
    wireMock.stubFor(
        get("/health")
            .inScenario("restart")
            .whenScenarioStateIs("up")
            .willReturn(okJson("{\"data\":{\"models_initialized\":false}}")));

    props.setPollInterval(Duration.ofMillis(200));
    final long start = System.nanoTime();
    assertTrue(server.awaitReady());
    assertTrue(System.nanoTime() - start >= 150_000_000L, "waits a poll interval between tries");
    wireMock.verify(2, getRequestedFor(urlEqualTo("/health")));
  }

  @Test
  @DisplayName("awaitReady gives up after the ready timeout")
  void awaitReadyGivesUp() throws InterruptedException {
    wireMock.stubFor(get("/health").willReturn(aResponse().withStatus(503)));
    props.setReadyTimeout(Duration.ofMillis(30));
    assertFalse(server.awaitReady());
  }

  @Test
  @DisplayName("queues the song, waits for the job and fetches its file")
  void composes() throws Exception {
    wireMock.stubFor(post("/release_task").willReturn(okJson(QUEUED)));
    wireMock.stubFor(
        post("/query_result")
            .inScenario("job")
            .whenScenarioStateIs(Scenario.STARTED)
            .willReturn(okJson("{\"data\":[{\"task_id\":\"t1\",\"status\":0}]}"))
            .willSetStateTo("done"));
    wireMock.stubFor(
        post("/query_result")
            .inScenario("job")
            .whenScenarioStateIs("done")
            .willReturn(okJson(DONE)));
    wireMock.stubFor(
        get(urlPathEqualTo("/v1/audio"))
            .withQueryParam("path", equalTo("/tmp/a.mp3"))
            .willReturn(aResponse().withStatus(200).withBody(MP3)));

    props.setPollInterval(Duration.ofMillis(100));
    final long start = System.nanoTime();
    assertArrayEquals(MP3, server.compose(song(96)));
    assertTrue(System.nanoTime() - start >= 150_000_000L, "waits a poll interval before each look");

    wireMock.verify(
        postRequestedFor(urlEqualTo("/release_task"))
            .withRequestBody(matchingJsonPath("$.prompt", equalTo("country, female vocal")))
            .withRequestBody(matchingJsonPath("$.lyrics", equalTo("[Verse 1]\nHello")))
            .withRequestBody(matchingJsonPath("$.audio_duration", equalTo("45")))
            .withRequestBody(matchingJsonPath("$.audio_format", equalTo("mp3")))
            .withRequestBody(matchingJsonPath("$.vocal_language", equalTo("en")))
            .withRequestBody(matchingJsonPath("$.batch_size", equalTo("1")))
            .withRequestBody(matchingJsonPath("$.thinking", equalTo("true")))
            .withRequestBody(matchingJsonPath("$.use_cot_caption", equalTo("false")))
            .withRequestBody(matchingJsonPath("$.use_cot_language", equalTo("false")))
            .withRequestBody(matchingJsonPath("$.bpm", equalTo("96")))
            .withRequestBody(notMatching(".*inference_steps.*"))
            // No h2c upgrade: uvicorn refuses a body that comes with one.
            .withoutHeader("Upgrade"));
    wireMock.verify(
        2,
        postRequestedFor(urlEqualTo("/query_result"))
            .withRequestBody(matchingJsonPath("$.task_id_list[0]", equalTo("t1"))));
  }

  @Test
  @DisplayName("asks for the configured number of rendering steps")
  void inferenceSteps() throws Exception {
    props.setInferenceSteps(50);
    wireMock.stubFor(post("/release_task").willReturn(okJson(QUEUED)));
    wireMock.stubFor(post("/query_result").willReturn(okJson(DONE)));
    wireMock.stubFor(
        get(urlPathEqualTo("/v1/audio")).willReturn(aResponse().withStatus(200).withBody(MP3)));

    server.compose(song(null));

    wireMock.verify(
        postRequestedFor(urlEqualTo("/release_task"))
            .withRequestBody(matchingJsonPath("$.inference_steps", equalTo("50"))));
  }

  @Test
  @DisplayName("sends no bpm when the song has none")
  void noBpm() throws Exception {
    wireMock.stubFor(post("/release_task").willReturn(okJson(QUEUED)));
    wireMock.stubFor(post("/query_result").willReturn(okJson(DONE)));
    wireMock.stubFor(
        get(urlPathEqualTo("/v1/audio")).willReturn(aResponse().withStatus(200).withBody(MP3)));

    server.compose(song(null));

    wireMock.verify(
        postRequestedFor(urlEqualTo("/release_task")).withRequestBody(notMatching(".*bpm.*")));
  }

  private String reason(final Song song) {
    return assertThrows(MusicException.class, () -> server.compose(song)).reason();
  }

  @Test
  @DisplayName("a refused or erroring request is a MusicException with the reason")
  void refused() {
    wireMock.stubFor(post("/release_task").willReturn(okJson("{\"data\":{}}")));
    assertEquals("refused", reason(song(null)));
    wireMock.stubFor(post("/release_task").willReturn(aResponse().withStatus(500)));
    assertEquals("http_500", reason(song(null)));
  }

  @Test
  @DisplayName("a failed job, or one with no file, is a MusicException")
  void failedJob() {
    wireMock.stubFor(post("/release_task").willReturn(okJson(QUEUED)));
    wireMock.stubFor(
        post("/query_result").willReturn(okJson("{\"data\":[{\"task_id\":\"t1\",\"status\":2}]}")));
    assertEquals("failed", reason(song(null)));
    // Nothing is fetched for a job without a file, whatever the server would answer.
    wireMock.stubFor(get(anyUrl()).willReturn(aResponse().withStatus(200).withBody(MP3)));
    wireMock.stubFor(
        post("/query_result")
            .willReturn(
                okJson("{\"data\":[{\"task_id\":\"t1\",\"status\":1,\"result\":\"[]\"}]}")));
    assertEquals("no_audio", reason(song(null)));
    wireMock.stubFor(
        post("/query_result").willReturn(okJson("{\"data\":[{\"task_id\":\"t1\",\"status\":1}]}")));
    assertEquals("no_audio", reason(song(null)));
  }

  @Test
  @DisplayName("an audio file that is missing or empty is a MusicException")
  void noAudio() {
    wireMock.stubFor(post("/release_task").willReturn(okJson(QUEUED)));
    wireMock.stubFor(post("/query_result").willReturn(okJson(DONE)));
    wireMock.stubFor(get(urlPathEqualTo("/v1/audio")).willReturn(aResponse().withStatus(404)));
    assertEquals("no_audio", reason(song(null)));
    wireMock.stubFor(
        get(urlPathEqualTo("/v1/audio"))
            .willReturn(aResponse().withStatus(404).withBody("no such file")));
    assertEquals("no_audio", reason(song(null)));
    wireMock.stubFor(get(urlPathEqualTo("/v1/audio")).willReturn(aResponse().withStatus(200)));
    assertEquals("no_audio", reason(song(null)));
  }

  @Test
  @DisplayName("a job still running after the timeout is a MusicException")
  void timesOut() {
    wireMock.stubFor(post("/release_task").willReturn(okJson(QUEUED)));
    wireMock.stubFor(post("/query_result").willReturn(okJson("{\"data\":[{\"status\":0}]}")));
    props.setTimeout(Duration.ofMillis(30));
    assertEquals("timeout", reason(song(null)));
  }

  @Test
  @DisplayName("a server that is down is an IOException")
  void down() {
    wireMock.stop();
    assertThrows(IOException.class, () -> server.compose(song(null)));
  }
}
