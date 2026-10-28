package com.lantz.airouter.mealie;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@DisplayName("VideoFrameService")
class VideoFrameServiceTest {

  @TempDir Path scripts;

  private WireMockServer wireMock;
  private MealieProperties props;
  private VideoFrameService service;

  @BeforeEach
  void setUp() {
    wireMock = new WireMockServer(WireMockConfiguration.options().dynamicPort());
    wireMock.start();
    props = new MealieProperties();
    props.setVisionUrl("http://localhost:" + wireMock.port() + "/v1/chat/completions");
    service = new VideoFrameService(props, new ObjectMapper());
  }

  @AfterEach
  void tearDown() {
    wireMock.stop();
  }

  /**
   * Installs a fake ffmpeg. A probe call ({@code -i <file>} only) prints {@code probeOutput}; an
   * extract call writes {@code frames} JPEGs next to its output pattern and logs its args to {@code
   * args.txt}.
   */
  private void fakeFfmpeg(String probeOutput, int frames) throws Exception {
    Path script = scripts.resolve("ffmpeg");
    Files.writeString(
        script,
        "#!/bin/bash\n"
            + "if [ $# -eq 3 ]; then echo '"
            + probeOutput
            + "'; exit 1; fi\n"
            + "echo \"$@\" > '"
            + scripts.resolve("args.txt")
            + "'\n"
            + "out=\"${@: -1}\"; dir=$(dirname \"$out\")\n"
            + "for ((i=1; i<="
            + frames
            + "; i++)); do printf \"img$i\" > \"$dir/frame$(printf %03d $i).jpg\"; done\n");
    Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwxr-xr-x"));
    props.setFfmpegPath(script.toString());
  }

  private void stubVision(String content) {
    wireMock.stubFor(
        post(urlPathEqualTo("/v1/chat/completions"))
            .willReturn(
                okJson(
                    "{\"choices\":[{\"message\":{\"content\":"
                        + new ObjectMapper().valueToTree(content)
                        + "}}]}")));
  }

  @Test
  @DisplayName("describe samples frames, batches them to the vision model, and labels batches")
  void describeBatches() throws Exception {
    fakeFfmpeg("  Duration: 00:00:41.30, start: 0.000000, bitrate: 1155 kb/s", 3);
    props.setFramesPerBatch(2);
    stubVision("  half an onion  ");

    String notes = service.describe(new byte[] {1}, "media.mp4");

    assertEquals("Frames 1-2:\nhalf an onion\n\nFrames 3-3:\nhalf an onion", notes);
    wireMock.verify(2, postRequestedFor(urlPathEqualTo("/v1/chat/completions")));
    wireMock.verify(
        postRequestedFor(urlPathEqualTo("/v1/chat/completions"))
            .withRequestBody(containing("\"model\":\"vision\""))
            .withRequestBody(containing("data:image/jpeg;base64,")));
    String args = Files.readString(scripts.resolve("args.txt"));
    assertTrue(args.contains("fps=1.0000,scale=512:-2"), args);
    assertTrue(args.contains("input.mp4"), args);
  }

  @Test
  @DisplayName("long videos are sampled below one frame per second to stay within max-frames")
  void longVideoLowersFps() throws Exception {
    fakeFfmpeg("Duration: 01:00:00.00", 1);
    stubVision("x");

    service.describe(new byte[] {1}, "clip");

    String args = Files.readString(scripts.resolve("args.txt"));
    assertTrue(args.contains("fps=0.0167,"), args);
    assertTrue(args.contains("-frames:v 60"), args);
    assertTrue(args.contains("input "), "no extension for a bare filename: " + args);
  }

  @Test
  @DisplayName("unknown duration falls back to one frame per second; odd extensions are dropped")
  void unknownDuration() throws Exception {
    fakeFfmpeg("no duration here", 1);
    stubVision("x");

    service.describe(new byte[] {1}, "weird.name with space");

    String args = Files.readString(scripts.resolve("args.txt"));
    assertTrue(args.contains("fps=1.0000,"), args);
    assertTrue(args.contains("input "), args);
  }

  @Test
  @DisplayName("audio-only input yields no frames and no vision call")
  void audioOnly() throws Exception {
    fakeFfmpeg("Duration: 00:00:10.00", 0);

    assertEquals("", service.describe(new byte[] {1}, "a.m4a"));
    wireMock.verify(0, postRequestedFor(urlPathEqualTo("/v1/chat/completions")));
  }

  @Test
  @DisplayName("blank vision batches are skipped")
  void blankBatchSkipped() throws Exception {
    stubVision("   ");
    assertEquals("", service.readFrames(List.of(new byte[] {1})));
  }

  @Test
  @DisplayName("vision error is swallowed by describe")
  void visionError() throws Exception {
    fakeFfmpeg("Duration: 00:00:05.00", 1);
    wireMock.stubFor(
        post(urlPathEqualTo("/v1/chat/completions"))
            .willReturn(aResponse().withStatus(503).withBody("busy")));

    assertEquals("", service.describe(new byte[] {1}, null));
    assertThrows(RuntimeException.class, () -> service.readFrames(List.of(new byte[] {1})));
  }

  @Test
  @DisplayName("missing ffmpeg is swallowed by describe")
  void missingFfmpeg() {
    props.setFfmpegPath(scripts.resolve("does-not-exist").toString());
    assertEquals("", service.describe(new byte[] {1}, "v.mp4"));
  }

  @Test
  @DisplayName("ffmpeg that hangs is killed after the timeout")
  void ffmpegTimeout() throws Exception {
    Path script = scripts.resolve("ffmpeg");
    Files.writeString(script, "#!/bin/bash\nexec sleep 30\n");
    Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwxr-xr-x"));
    props.setFfmpegPath(script.toString());
    props.setFfmpegTimeoutSeconds(1);

    assertThrows(Exception.class, () -> service.extractFrames(new byte[] {1}, "v.mp4"));
  }

  @Test
  @DisplayName("parseDurationSeconds reads hours, minutes and fractional seconds")
  void parseDuration() {
    assertEquals(3723.5, VideoFrameService.parseDurationSeconds("Duration: 01:02:03.50, x"));
    assertEquals(41.0, VideoFrameService.parseDurationSeconds("Duration: 00:00:41, x"));
    assertEquals(0, VideoFrameService.parseDurationSeconds("Duration: N/A"));
  }
}
