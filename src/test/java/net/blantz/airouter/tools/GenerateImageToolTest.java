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
package net.blantz.airouter.tools;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static net.blantz.airouter.TestNet.LOOPBACK;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import net.blantz.airouter.config.LogCapture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;

@DisplayName("GenerateImageTool")
class GenerateImageToolTest {

  /** A minimal but valid 1x1 transparent PNG, base64-encoded. */
  private static final String PNG_BASE64 =
      "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAAC0lEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==";

  private WireMockServer wireMock;
  private GenerateImageTool tool;
  private String baseUrl;

  @BeforeEach
  void setUp() {
    wireMock =
        new WireMockServer(WireMockConfiguration.options().dynamicPort().bindAddress(LOOPBACK));
    wireMock.start();
    baseUrl = "http://" + LOOPBACK + ":" + wireMock.port();
    tool = new GenerateImageTool();
    // Image-generation config
    tool.setImageUrl(baseUrl);
    tool.setImageModel("flux-test");
    tool.setImageWidth(0);
    tool.setImageHeight(0);
    tool.setImageTimeout("30s");
    tool.setRouterBaseUrl("http://router.test:8080");
    tool.setAllowedUrls(List.of(baseUrl));
    // Fast (enhancement) model config
    tool.setFastModelUrl(baseUrl);
    tool.setFastModelName("qwen-test");
    tool.setFastNumCtx(16384);
  }

  @AfterEach
  void tearDown() {
    // Production code calls Thread.currentThread().interrupt() on the
    // IOException/InterruptedException
    // path; clear the flag so WireMock's shutdown (CompletableFuture.get) is not interrupted.
    Thread.interrupted();
    wireMock.stop();
  }

  /** Remove any PNG files this test class produced so we don't litter /tmp. */
  private void cleanupGenerated(String result) throws Exception {
    for (String line : result.split("\n")) {
      if (line.startsWith("URL:")) {
        String url = line.substring(4).strip();
        String filename = url.substring(url.lastIndexOf('/') + 1);
        Files.deleteIfExists(GenerateImageTool.IMAGE_DIR.resolve(filename));
      }
    }
  }

  private void stubGenerateOk() {
    wireMock.stubFor(
        post(urlEqualTo("/api/generate"))
            .willReturn(
                aResponse().withStatus(200).withBody("{\"image\":\"" + PNG_BASE64 + "\"}")));
  }

  /** The image node answers, but only after a while. */
  private void stubGenerateSlow(final int delayMillis) {
    wireMock.stubFor(
        post(urlEqualTo("/api/generate"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withBody("{\"image\":\"" + PNG_BASE64 + "\"}")
                    .withFixedDelay(delayMillis)));
  }

  /** The generations under way, by prompt (and source image): what a duplicate request joins. */
  @SuppressWarnings("unchecked")
  private java.util.concurrent.ConcurrentHashMap<
          String, java.util.concurrent.CompletableFuture<String>>
      inProgress() {
    return (java.util.concurrent.ConcurrentHashMap<
            String, java.util.concurrent.CompletableFuture<String>>)
        ReflectionTestUtils.getField(tool, "inProgressImages");
  }

  private void stubSourceImage(String path, String contentType) {
    wireMock.stubFor(
        get(urlEqualTo(path))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", contentType)
                    .withBody(Base64.getDecoder().decode(PNG_BASE64))));
  }

  @Test
  @DisplayName("enhancement ON: enhances prompt, writes PNG, returns URL + Original prompt line")
  void enhanceOnSuccess() throws Exception {
    tool.setEnhancePrompt(true);
    wireMock.stubFor(
        post(urlEqualTo("/api/chat"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withBody("{\"message\":{\"content\":\"A highly detailed enhanced scene\"}}")));
    stubGenerateOk();

    String result = tool.generateImage("a cat");

    try {
      assertAll(
          () -> assertTrue(result.contains("Image generated successfully.")),
          () -> assertTrue(result.contains("URL:    http://router.test:8080/images/generated_")),
          () -> assertTrue(result.contains("Model:  flux-test")),
          () -> assertTrue(result.contains("Prompt: A highly detailed enhanced scene")),
          () -> assertTrue(result.contains("Original prompt: a cat")));
      // A PNG file was actually written
      String url = null;
      for (String line : result.split("\n")) {
        if (line.startsWith("URL:")) url = line.substring(4).strip();
      }
      String filename = url.substring(url.lastIndexOf('/') + 1);
      Path written = GenerateImageTool.IMAGE_DIR.resolve(filename);
      assertTrue(Files.exists(written), "PNG should have been written");
      assertTrue(Files.size(written) > 0, "PNG should be non-empty");
      // enhancement endpoint was actually called, with thinking disabled
      wireMock.verify(
          postRequestedFor(urlEqualTo("/api/chat"))
              .withRequestBody(matchingJsonPath("$.think", equalTo("false")))
              // Ai-router#8: the fast model's own context, not 2048, so Ollama doesn't reload it.
              .withRequestBody(matchingJsonPath("$.options.num_ctx", equalTo("16384"))));
    } finally {
      cleanupGenerated(result);
    }
  }

  @Test
  @DisplayName("enhancement OFF: uses raw prompt, no /api/chat call, no Original prompt line")
  void enhanceOffSuccess() throws Exception {
    tool.setEnhancePrompt(false);
    stubGenerateOk();

    String result = tool.generateImage("a dog on a beach");

    try {
      assertAll(
          () -> assertTrue(result.endsWith("\nPrompt: a dog on a beach"), result),
          () -> assertFalse(result.contains("Original prompt:")));
      // enhancement endpoint must NOT be hit when disabled
      wireMock.verify(0, postRequestedFor(urlEqualTo("/api/chat")));
      // with no source image and no size set, the image node is sent neither
      wireMock.verify(
          postRequestedFor(urlEqualTo("/api/generate"))
              .withRequestBody(notMatching(".*images.*"))
              .withRequestBody(notMatching(".*options.*")));
    } finally {
      cleanupGenerated(result);
    }
  }

  @Test
  @DisplayName("enhancement falls back to original when chat returns non-200")
  void enhanceNon200FallsBack() throws Exception {
    tool.setEnhancePrompt(true);
    wireMock.stubFor(
        post(urlEqualTo("/api/chat")).willReturn(aResponse().withStatus(500).withBody("boom")));
    stubGenerateOk();

    String result = tool.generateImage("a sunset");

    try {
      // Enhanced == original → no "Original prompt" line, and prompt is the raw text
      assertAll(
          () -> assertTrue(result.contains("Prompt: a sunset")),
          () -> assertFalse(result.contains("Original prompt:")));
    } finally {
      cleanupGenerated(result);
    }
  }

  @Test
  @DisplayName("enhancement falls back to original when chat returns empty content")
  void enhanceEmptyContentFallsBack() throws Exception {
    tool.setEnhancePrompt(true);
    wireMock.stubFor(
        post(urlEqualTo("/api/chat"))
            .willReturn(
                aResponse().withStatus(200).withBody("{\"message\":{\"content\":\"   \"}}")));
    stubGenerateOk();

    String result = tool.generateImage("a forest");
    try {
      assertTrue(result.contains("Prompt: a forest"));
      assertFalse(result.contains("Original prompt:"));
    } finally {
      cleanupGenerated(result);
    }
  }

  @Test
  @DisplayName("enhancement falls back to original when chat endpoint is unreachable (exception)")
  void enhanceUnreachableFallsBack() throws Exception {
    tool.setEnhancePrompt(true);
    tool.setFastModelUrl("http://localhost:1");
    stubGenerateOk();

    String result = tool.generateImage("a mountain");
    try {
      assertTrue(result.contains("Prompt: a mountain"));
      assertFalse(result.contains("Original prompt:"));
    } finally {
      cleanupGenerated(result);
    }
  }

  @Test
  @DisplayName("uses the 'response' field when 'image' is absent, and strips a data-URI prefix")
  void usesResponseFieldWithDataUriPrefix() throws Exception {
    tool.setEnhancePrompt(false);
    wireMock.stubFor(
        post(urlEqualTo("/api/generate"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withBody("{\"response\":\"data:image/png;base64," + PNG_BASE64 + "\"}")));

    String result = tool.generateImage("a robot");
    try {
      assertTrue(result.contains("Image generated successfully."));
      String url = null;
      for (String line : result.split("\n")) {
        if (line.startsWith("URL:")) url = line.substring(4).strip();
      }
      String filename = url.substring(url.lastIndexOf('/') + 1);
      assertTrue(Files.exists(GenerateImageTool.IMAGE_DIR.resolve(filename)));
    } finally {
      cleanupGenerated(result);
    }
  }

  @Test
  @DisplayName("includes width/height options when configured (>0)")
  void includesDimensionOptions() throws Exception {
    tool.setEnhancePrompt(false);
    tool.setImageWidth(512);
    tool.setImageHeight(768);
    stubGenerateOk();

    String result = tool.generateImage("a castle");
    try {
      assertTrue(result.contains("Image generated successfully."));
      wireMock.verify(
          postRequestedFor(urlEqualTo("/api/generate"))
              .withRequestBody(matchingJsonPath("$.options.width", equalTo("512")))
              .withRequestBody(matchingJsonPath("$.options.height", equalTo("768"))));
    } finally {
      cleanupGenerated(result);
    }
  }

  @Test
  @DisplayName("non-numeric timeout string is ignored, generation still succeeds")
  void invalidTimeoutIgnored() throws Exception {
    tool.setEnhancePrompt(false);
    tool.setImageTimeout("notanumbers");
    stubGenerateOk();

    String result = tool.generateImage("a ship");
    try {
      assertTrue(result.contains("Image generated successfully."));
    } finally {
      cleanupGenerated(result);
    }
  }

  @Test
  @DisplayName("null timeout property is tolerated")
  void nullTimeoutTolerated() throws Exception {
    tool.setEnhancePrompt(false);
    tool.setImageTimeout(null);
    stubGenerateOk();

    String result = tool.generateImage("a tree");
    try {
      assertTrue(result.contains("Image generated successfully."));
    } finally {
      cleanupGenerated(result);
    }
  }

  @Test
  @DisplayName("throws when Ollama returns a non-200 status")
  void throwsOnNon200() {
    tool.setEnhancePrompt(false);
    wireMock.stubFor(
        post(urlEqualTo("/api/generate"))
            .willReturn(aResponse().withStatus(500).withBody("model crashed")));

    RuntimeException ex =
        assertThrows(RuntimeException.class, () -> tool.generateImage("a glitch"));
    // Wrapped IllegalStateException surfaces as a RuntimeException via the IO path? No —
    // the IllegalStateException for non-200 escapes directly (not caught by IOException catch).
    assertTrue(ex.getMessage().contains("HTTP 500"));
  }

  @Test
  @DisplayName("throws when Ollama returns no image/response data")
  void throwsOnEmptyData() {
    tool.setEnhancePrompt(false);
    wireMock.stubFor(
        post(urlEqualTo("/api/generate"))
            .willReturn(aResponse().withStatus(200).withBody("{\"done\":true}")));

    IllegalStateException ex =
        assertThrows(IllegalStateException.class, () -> tool.generateImage("nothing"));
    assertTrue(ex.getMessage().contains("no image data"));
  }

  @Test
  @DisplayName("throws RuntimeException wrapping IOException when endpoint is unreachable")
  void throwsOnUnreachable() {
    tool.setEnhancePrompt(false);
    tool.setImageUrl("http://localhost:1");

    RuntimeException ex = assertThrows(RuntimeException.class, () -> tool.generateImage("a void"));
    assertTrue(ex.getMessage().contains("Image generation failed"));
    // The failure leaves the calling thread marked interrupted (tearDown clears it).
    assertTrue(Thread.interrupted());
  }

  @Test
  @DisplayName("the timeout is in seconds: an image node slower than it fails the generation")
  void anImageNodeSlowerThanTheTimeoutFails() {
    tool.setEnhancePrompt(false);
    tool.setImageTimeout("1s");
    stubGenerateSlow(1500);

    RuntimeException ex =
        assertThrows(RuntimeException.class, () -> tool.generateImage("a slow barn"));
    assertTrue(ex.getMessage().contains("Image generation failed"), ex.getMessage());
  }

  @Test
  @DisplayName("a timeout with no unit is not read as seconds: the default applies")
  void aTimeoutWithNoUnitIsNotReadAsSeconds() throws Exception {
    tool.setEnhancePrompt(false);
    // Read as "1" with a unit after it, this would give up after a second.
    tool.setImageTimeout("15");
    stubGenerateSlow(1500);

    String result = tool.generateImage("a patient barn");
    try {
      assertTrue(result.startsWith("Image generated successfully."), result);
    } finally {
      cleanupGenerated(result);
    }
  }

  @Test
  @DisplayName("blank prompt throws IllegalArgumentException")
  void blankPromptThrows() {
    assertThrows(IllegalArgumentException.class, () -> tool.generateImage("   "));
  }

  @Test
  @DisplayName("null prompt throws IllegalArgumentException")
  void nullPromptThrows() {
    assertThrows(IllegalArgumentException.class, () -> tool.generateImage(null));
  }

  @Test
  @DisplayName("includes only width when height is 0; any width above 0 counts")
  void includesWidthOnly() throws Exception {
    tool.setEnhancePrompt(false);
    tool.setImageWidth(1);
    tool.setImageHeight(0);
    stubGenerateOk();

    String result = tool.generateImage("a key");
    try {
      assertTrue(result.contains("Image generated successfully."));
      wireMock.verify(
          postRequestedFor(urlEqualTo("/api/generate"))
              .withRequestBody(matchingJsonPath("$.options.width", equalTo("1")))
              .withRequestBody(notMatching(".*\"height\".*")));
    } finally {
      cleanupGenerated(result);
    }
  }

  @Test
  @DisplayName("includes only height when width is 0; any height above 0 counts")
  void includesHeightOnly() throws Exception {
    tool.setEnhancePrompt(false);
    tool.setImageWidth(0);
    tool.setImageHeight(1);
    stubGenerateOk();

    String result = tool.generateImage("a lock");
    try {
      assertTrue(result.contains("Image generated successfully."));
      wireMock.verify(
          postRequestedFor(urlEqualTo("/api/generate"))
              .withRequestBody(matchingJsonPath("$.options.height", equalTo("1")))
              .withRequestBody(notMatching(".*\"width\".*")));
    } finally {
      cleanupGenerated(result);
    }
  }

  @Test
  @DisplayName("timeout ending in 's' but non-numeric is swallowed (NumberFormatException branch)")
  void timeoutEndsWithSButNonNumeric() throws Exception {
    tool.setEnhancePrompt(false);
    tool.setImageTimeout("xs");
    stubGenerateOk();

    String result = tool.generateImage("an owl");
    try {
      assertTrue(result.contains("Image generated successfully."));
    } finally {
      cleanupGenerated(result);
    }
  }

  @Test
  @DisplayName("duplicate concurrent request returns the in-progress future's result")
  void duplicateInProgressRequest() throws Exception {
    tool.setEnhancePrompt(false);

    // Pre-seed the in-progress map with a completed future keyed by the normalized prompt.
    @SuppressWarnings("unchecked")
    java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.CompletableFuture<String>>
        inProgress =
            (java.util.concurrent.ConcurrentHashMap<
                    String, java.util.concurrent.CompletableFuture<String>>)
                ReflectionTestUtils.getField(tool, "inProgressImages");
    java.util.concurrent.CompletableFuture<String> done =
        java.util.concurrent.CompletableFuture.completedFuture("dedup-result-from-first-caller");
    inProgress.put("a shared prompt", done);

    String result = tool.generateImage("  A Shared Prompt  ");
    assertEquals("dedup-result-from-first-caller", result);
    // No HTTP call should have been made by the second caller.
    wireMock.verify(0, postRequestedFor(urlEqualTo("/api/generate")));
  }

  @Test
  @DisplayName("a chat answer that isn't 200 is not used, even when its body reads like an answer")
  void aNon200ChatAnswerIsNotUsedWhateverItsBodySays() throws Exception {
    tool.setEnhancePrompt(true);
    wireMock.stubFor(
        post(urlEqualTo("/api/chat"))
            .willReturn(
                aResponse()
                    .withStatus(503)
                    .withBody("{\"message\":{\"content\":\"A highly detailed enhanced scene\"}}")));
    stubGenerateOk();

    String result = tool.generateImage("a sunset");

    try {
      assertTrue(result.contains("Prompt: a sunset"), result);
      assertFalse(result.contains("enhanced scene"), result);
    } finally {
      cleanupGenerated(result);
    }
  }

  @Test
  @DisplayName("the log says whether the prompt sent to the image model was enhanced or unchanged")
  void theLogSaysWhetherThePromptWasEnhanced() throws Exception {
    stubGenerateOk();
    final List<String> sent = new java.util.ArrayList<>();
    try (LogCapture log = new LogCapture(GenerateImageTool.class)) {
      tool.setEnhancePrompt(true);
      wireMock.stubFor(
          post(urlEqualTo("/api/chat"))
              .willReturn(
                  aResponse()
                      .withStatus(200)
                      .withBody(
                          "{\"message\":{\"content\":\"A highly detailed enhanced scene\"}}")));
      cleanupGenerated(tool.generateImage("a cat"));
      wireMock.stubFor(
          post(urlEqualTo("/api/chat")).willReturn(aResponse().withStatus(500).withBody("x")));
      cleanupGenerated(tool.generateImage("a dog"));
      log.lines().stream().filter(l -> l.contains("sending to model")).forEach(sent::add);
    }
    assertEquals(
        List.of(
            "GenerateImageTool.generateImage: sending to model='flux-test' (enhanced)",
            "GenerateImageTool.generateImage: sending to model='flux-test' (unchanged)"),
        sent);
  }

  @Test
  @DisplayName("dedup key of a reference image is its own: a pre-seeded ref key short-circuits")
  void dedupKeyOfAReferenceImageIsItsOwn() {
    tool.setEnhancePrompt(false);
    @SuppressWarnings("unchecked")
    java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.CompletableFuture<String>>
        inProgress =
            (java.util.concurrent.ConcurrentHashMap<
                    String, java.util.concurrent.CompletableFuture<String>>)
                ReflectionTestUtils.getField(tool, "inProgressImages");
    inProgress.put(
        "ref:http://ref.test/prev.png|tweak it",
        java.util.concurrent.CompletableFuture.completedFuture("dedup-ref-result"));

    assertEquals(
        "dedup-ref-result", tool.generateImage("Tweak It", "http://ref.test/prev.png", null));
    wireMock.verify(0, postRequestedFor(urlEqualTo("/api/generate")));
  }

  @Test
  @DisplayName("duplicate request whose in-progress future failed wraps the error")
  void duplicateInProgressFailedFuture() {
    tool.setEnhancePrompt(false);

    @SuppressWarnings("unchecked")
    java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.CompletableFuture<String>>
        inProgress =
            (java.util.concurrent.ConcurrentHashMap<
                    String, java.util.concurrent.CompletableFuture<String>>)
                ReflectionTestUtils.getField(tool, "inProgressImages");
    java.util.concurrent.CompletableFuture<String> failed =
        new java.util.concurrent.CompletableFuture<>();
    failed.completeExceptionally(new IllegalStateException("first caller blew up"));
    inProgress.put("boom prompt", failed);

    RuntimeException ex =
        assertThrows(RuntimeException.class, () -> tool.generateImage("Boom Prompt"));
    assertTrue(ex.getMessage().contains("Image generation failed"));
  }

  @ParameterizedTest(name = "isImageRequest verb+noun \"{0}\" -> {1}")
  @CsvSource({
    "generate an image of a cat, true",
    "create a picture please, true",
    "draw a photo, true",
    "make a photograph, true",
    "paint an illustration, true",
    "render some artwork, true",
    "produce a portrait, true",
    "render a painting, true",
    "make a drawing, true",
    "create a landscape, true",
    "generate a poem, false",
    "describe this scenery, false",
    "show me a tutorial, false",
    "Explain why withdrawing troops can destabilize a region, false",
    "How do I withdraw money from my savings account?, false",
    "Draw a comparison between Stoic and Epicurean ethics, false",
    "make up a story about a photographer, false",
    "I love this picture, false",
    "Generate three pictures of foxes, true",
    "DRAW A PORTRAIT, true"
  })
  @DisplayName("isImageRequest requires both a verb and an image noun")
  void isImageRequestMatrix(String prompt, boolean expected) {
    assertEquals(expected, GenerateImageTool.isImageRequest(prompt));
  }

  @ParameterizedTest(name = "isImageRequest null/blank \"{0}\"")
  @ValueSource(strings = {"", "   "})
  @DisplayName("isImageRequest returns false for blank prompts")
  void isImageRequestBlank(String prompt) {
    assertFalse(GenerateImageTool.isImageRequest(prompt));
  }

  @Test
  @DisplayName("isImageRequest returns false for null")
  void isImageRequestNull() {
    assertFalse(GenerateImageTool.isImageRequest(null));
  }

  @Test
  @DisplayName("generateImageContent returns text block + inline base64 image block")
  void generateImageContentIncludesImageBlock() throws Exception {
    tool.setEnhancePrompt(false);
    stubGenerateOk();

    ArrayNode content = tool.generateImageContent("a teapot", null, null);
    String resultText = content.get(0).path("text").asText();
    try {
      assertAll(
          () -> assertEquals("text", content.get(0).path("type").asText()),
          () -> assertTrue(content.get(0).path("text").asText().contains("Image generated")),
          () -> assertEquals(2, content.size()),
          () -> assertEquals("image", content.get(1).path("type").asText()),
          () -> assertEquals("image/png", content.get(1).path("mimeType").asText()),
          () -> assertFalse(content.get(1).path("data").asText().isBlank()),
          // the inline data must be valid base64
          () ->
              assertDoesNotThrow(
                  () -> Base64.getDecoder().decode(content.get(1).path("data").asText())));
    } finally {
      cleanupGenerated(resultText);
    }
  }

  @Test
  @DisplayName("with no saved picture to attach, the content is the text block alone")
  void withNoSavedPictureTheContentIsTheTextAlone(@org.junit.jupiter.api.io.TempDir Path dir)
      throws Exception {
    tool.setImageDir(dir.toString());
    // A result with no URL line, and one whose picture is no longer in the folder.
    inProgress()
        .put("cached", java.util.concurrent.CompletableFuture.completedFuture("no link here"));
    inProgress()
        .put(
            "gone",
            java.util.concurrent.CompletableFuture.completedFuture(
                "URL: http://r.test/images/missing.png"));

    ArrayNode noLink = tool.generateImageContent("cached", null, null);
    ArrayNode noFile = tool.generateImageContent("gone", null, null);

    assertEquals(1, noLink.size());
    assertEquals("no link here", noLink.get(0).path("text").asText());
    assertEquals(1, noFile.size());
    assertFalse(Files.exists(dir.resolve("missing.png")));
  }

  // ── reference_image_url / edit_image_url ────────────────────────────────

  @Test
  @DisplayName(
      "reference_image_url: enhancement still runs, image bytes attached, result notes Reference")
  void referenceImageEnhancesAndAttachesImage() throws Exception {
    tool.setEnhancePrompt(true);
    wireMock.stubFor(
        post(urlEqualTo("/api/chat"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withBody("{\"message\":{\"content\":\"enhanced with reference\"}}")));
    stubSourceImage("/ref.png", "image/png");
    stubGenerateOk();

    String refUrl = baseUrl + "/ref.png";
    String result = tool.generateImage("make something like this", refUrl, null);
    try {
      assertAll(
          () -> assertTrue(result.contains("Prompt: enhanced with reference")),
          () -> assertTrue(result.contains("Reference: " + refUrl)),
          () -> assertFalse(result.contains("Edited from:")));
      wireMock.verify(postRequestedFor(urlEqualTo("/api/chat")));
      // the image node gets the reference's own bytes, base64
      wireMock.verify(
          postRequestedFor(urlEqualTo("/api/generate"))
              .withRequestBody(matchingJsonPath("$.images[0]", equalTo(PNG_BASE64))));
    } finally {
      cleanupGenerated(result);
    }
  }

  @Test
  @DisplayName("edit_image_url: enhancement is skipped even when enabled, image bytes attached")
  void editImageSkipsEnhancementAndAttachesImage() throws Exception {
    tool.setEnhancePrompt(true);
    stubSourceImage("/prev.png", "image/png");
    stubGenerateOk();

    String editUrl = baseUrl + "/prev.png";
    String result = tool.generateImage("make the sky darker", null, editUrl);
    try {
      assertAll(
          () -> assertTrue(result.contains("Prompt: make the sky darker")),
          () -> assertFalse(result.contains("Original prompt:")),
          () -> assertTrue(result.contains("Edited from: " + editUrl)),
          () -> assertFalse(result.contains("Reference:")));
      wireMock.verify(0, postRequestedFor(urlEqualTo("/api/chat")));
      wireMock.verify(
          postRequestedFor(urlEqualTo("/api/generate"))
              .withRequestBody(matchingJsonPath("$.images[0]", equalTo(PNG_BASE64))));
    } finally {
      cleanupGenerated(result);
    }
  }

  @Test
  @DisplayName("providing both reference_image_url and edit_image_url throws")
  void bothSourceUrlsThrows() {
    IllegalArgumentException ex =
        assertThrows(
            IllegalArgumentException.class,
            () -> tool.generateImage("x", "http://a.test/one.png", "http://a.test/two.png"));
    assertTrue(ex.getMessage().contains("not both"));
  }

  @Test
  @DisplayName("malformed source URL throws IllegalArgumentException")
  void malformedSourceUrlThrows() {
    IllegalArgumentException ex =
        assertThrows(
            IllegalArgumentException.class, () -> tool.generateImage("x", "not a url", null));
    assertTrue(ex.getMessage().contains("Invalid image URL"));
  }

  @Test
  @DisplayName("non-http(s) scheme for source URL throws")
  void nonHttpSchemeThrows() {
    IllegalArgumentException ex =
        assertThrows(
            IllegalArgumentException.class,
            () -> tool.generateImage("x", "ftp://example.com/a.png", null));
    assertTrue(ex.getMessage().contains("http or https"));

    // https is taken: the fetch is tried, and fails here only because WireMock speaks plain http
    String https = "https://" + LOOPBACK + ":" + wireMock.port();
    tool.setAllowedUrls(List.of(https));
    IllegalArgumentException tried =
        assertThrows(
            IllegalArgumentException.class, () -> tool.generateImage("x", https + "/x.png", null));
    assertTrue(tried.getMessage().contains("Could not fetch image URL"), tried.getMessage());
  }

  @Test
  @DisplayName("interrupted while it fetches a source image: it fails and stays interrupted")
  void interruptedSourceFetchLeavesTheThreadInterrupted() {
    wireMock.stubFor(
        get(urlEqualTo("/slow.png"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", "image/png")
                    .withBody(Base64.getDecoder().decode(PNG_BASE64))
                    .withFixedDelay(2000)));
    Thread.currentThread().interrupt();

    RuntimeException ex =
        assertThrows(
            RuntimeException.class, () -> tool.generateImage("x", baseUrl + "/slow.png", null));

    assertTrue(ex.getMessage().contains("Could not fetch image URL"), ex.getMessage());
    assertTrue(Thread.interrupted(), "the caller can still see it was interrupted");
  }

  @Test
  @DisplayName("source image fetch returning non-200 throws")
  void sourceFetchNon200Throws() {
    wireMock.stubFor(get(urlEqualTo("/missing.png")).willReturn(aResponse().withStatus(404)));
    IllegalArgumentException ex =
        assertThrows(
            IllegalArgumentException.class,
            () -> tool.generateImage("x", baseUrl + "/missing.png", null));
    assertTrue(ex.getMessage().contains("HTTP 404"));
  }

  @Test
  @DisplayName("source URL returning non-image content-type throws")
  void sourceWrongContentTypeThrows() {
    wireMock.stubFor(
        get(urlEqualTo("/notimage"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", "text/html")
                    .withBody("<html/>")));
    IllegalArgumentException ex =
        assertThrows(
            IllegalArgumentException.class,
            () -> tool.generateImage("x", baseUrl + "/notimage", null));
    assertTrue(ex.getMessage().contains("did not return an image"));
  }

  @Test
  @DisplayName("a source image of exactly the size cap is taken; a larger one throws")
  void sourceImageTooLargeThrows() throws Exception {
    tool.setEnhancePrompt(false);
    wireMock.stubFor(
        get(urlEqualTo("/max.png"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", "image/png")
                    .withBody(new byte[20 * 1024 * 1024])));
    stubGenerateOk();
    String atTheCap = tool.generateImage("change it", null, baseUrl + "/max.png");
    try {
      assertTrue(atTheCap.startsWith("Image generated successfully."), atTheCap);
    } finally {
      cleanupGenerated(atTheCap);
    }

    byte[] oversized = new byte[21 * 1024 * 1024];
    wireMock.stubFor(
        get(urlEqualTo("/huge.png"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", "image/png")
                    .withBody(oversized)));
    IllegalArgumentException ex =
        assertThrows(
            IllegalArgumentException.class,
            () -> tool.generateImage("x", baseUrl + "/huge.png", null));
    assertTrue(ex.getMessage().contains("too large"));
  }

  @Test
  @DisplayName("unreachable source URL throws IllegalArgumentException wrapping the IO failure")
  void sourceUnreachableThrows() {
    tool.setAllowedUrls(List.of("http://localhost:1/"));
    IllegalArgumentException ex =
        assertThrows(
            IllegalArgumentException.class,
            () -> tool.generateImage("x", "http://localhost:1/a.png", null));
    assertTrue(ex.getMessage().contains("Could not fetch image URL"));
  }

  @Test
  @DisplayName("a source image on this network is refused, the router's own images are not")
  void localSourceRefused() {
    tool.setAllowedUrls(List.of());
    IllegalArgumentException ex =
        assertThrows(
            IllegalArgumentException.class,
            () -> tool.generateImage("x", "http://10.0.0.247:11434/api/tags", null));
    assertTrue(ex.getMessage().contains("addresses on this network"));
    tool.setRouterBaseUrl(baseUrl + "/");
    wireMock.stubFor(
        get(urlEqualTo("/images/missing.png")).willReturn(aResponse().withStatus(404)));
    IllegalArgumentException notFound =
        assertThrows(
            IllegalArgumentException.class,
            () -> tool.generateImage("x", baseUrl + "/images/missing.png", null));
    assertFalse(notFound.getMessage().contains("addresses on this network"));
  }

  @Test
  @DisplayName(
      "dedup key includes the source image — a pre-seeded edit key short-circuits a matching call")
  void dedupKeyIncludesSourceImage() {
    tool.setEnhancePrompt(false);

    @SuppressWarnings("unchecked")
    java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.CompletableFuture<String>>
        inProgress =
            (java.util.concurrent.ConcurrentHashMap<
                    String, java.util.concurrent.CompletableFuture<String>>)
                ReflectionTestUtils.getField(tool, "inProgressImages");
    inProgress.put(
        "edit:http://ref.test/prev.png|tweak it",
        java.util.concurrent.CompletableFuture.completedFuture("dedup-edit-result"));

    String result = tool.generateImage("Tweak It", null, "http://ref.test/prev.png");
    assertEquals("dedup-edit-result", result);
    wireMock.verify(0, postRequestedFor(urlEqualTo("/api/generate")));
  }

  @Test
  @DisplayName(
      "dedup key with a different source image does not match a pre-seeded entry for another source")
  void dedupKeyDiffersForDifferentSource() throws Exception {
    tool.setEnhancePrompt(false);
    stubSourceImage("/other.png", "image/png");
    stubGenerateOk();

    @SuppressWarnings("unchecked")
    java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.CompletableFuture<String>>
        inProgress =
            (java.util.concurrent.ConcurrentHashMap<
                    String, java.util.concurrent.CompletableFuture<String>>)
                ReflectionTestUtils.getField(tool, "inProgressImages");
    inProgress.put(
        "edit:http://ref.test/prev.png|tweak it",
        java.util.concurrent.CompletableFuture.completedFuture("should-not-be-returned"));
    // Nor does the same wording with no source image at all.
    inProgress.put(
        "tweak it", java.util.concurrent.CompletableFuture.completedFuture("plain-cached"));

    String result = tool.generateImage("tweak it", null, baseUrl + "/other.png");
    try {
      assertNotEquals("should-not-be-returned", result);
      assertNotEquals("plain-cached", result);
      assertTrue(result.contains("Edited from: " + baseUrl + "/other.png"), result);
      wireMock.verify(1, postRequestedFor(urlEqualTo("/api/generate")));
    } finally {
      cleanupGenerated(result);
    }
  }

  @Test
  @DisplayName(
      "isImageRequest returns true for the edit-marker-prefixed prompt regardless of verb/noun")
  void isImageRequestTrueForEditMarker() {
    assertTrue(
        GenerateImageTool.isImageRequest("[[EDIT_IMAGE_URL:http://x/y.png]] make it darker"));
    assertTrue(GenerateImageTool.isImageRequest("[[EDIT_IMAGE_URL:http://x/y.png]] darker"));
  }

  @Test
  @DisplayName(
      "executor() threads prompt/reference/edit args from JSON, treating a blank optional as absent")
  void executorThreadsOptionalArgs() throws Exception {
    tool.setEnhancePrompt(false);
    stubSourceImage("/e.png", "image/png");
    stubGenerateOk();

    ObjectMapper mapper = new ObjectMapper();
    ObjectNode args = mapper.createObjectNode();
    args.put("prompt", "brighten it");
    args.put("edit_image_url", baseUrl + "/e.png");
    args.put("reference_image_url", "");

    ArrayNode content = tool.executor().execute(args, "session-1");
    String text = content.get(0).path("text").asText();
    try {
      assertTrue(text.contains("Edited from: " + baseUrl + "/e.png"));
    } finally {
      cleanupGenerated(text);
    }
  }

  @Test
  @DisplayName(
      "it is generate_image, matched by a request for a picture, with prompt (required) plus"
          + " optional reference/edit image URL params")
  void parametersShape() {
    var params = tool.parameters();
    assertAll(
        () -> assertEquals("generate_image", tool.name()),
        () -> assertTrue(tool.description().startsWith("Use this tool whenever the user asks")),
        () -> assertTrue(tool.matcher().test("draw a picture")),
        () -> assertFalse(tool.matcher().test("hello")),
        () -> assertEquals(3, params.size()),
        () -> assertEquals("prompt", params.get(0).name()),
        () -> assertFalse(params.get(0).optional()),
        () -> assertEquals("reference_image_url", params.get(1).name()),
        () -> assertTrue(params.get(1).optional()),
        () -> assertEquals("edit_image_url", params.get(2).name()),
        () -> assertTrue(params.get(2).optional()));
  }

  @Test
  @DisplayName("a caption from the captioner goes on its own line after the URL")
  void captionLine() throws Exception {
    tool.setEnhancePrompt(false);
    stubGenerateOk();
    net.blantz.airouter.service.ImageCaptioner captioner =
        org.mockito.Mockito.mock(net.blantz.airouter.service.ImageCaptioner.class);
    org.mockito.Mockito.when(captioner.caption(org.mockito.ArgumentMatchers.any()))
        .thenReturn(java.util.Optional.of("A cat on a mat."));
    tool.setCaptioner(captioner);

    String result = tool.generateImage("a cat");
    try {
      String[] lines = result.split("\n");
      assertTrue(lines[1].startsWith("URL:"));
      assertEquals("Caption: A cat on a mat.", lines[2]);
      org.mockito.Mockito.verify(captioner)
          .caption(org.mockito.ArgumentMatchers.argThat(b -> b.length > 0));
    } finally {
      cleanupGenerated(result);
    }
  }

  @Test
  @DisplayName("no caption, or no captioner: no caption line")
  void noCaptionLine() throws Exception {
    tool.setEnhancePrompt(false);
    stubGenerateOk();
    String bare = tool.generateImage("a dog");
    net.blantz.airouter.service.ImageCaptioner captioner =
        org.mockito.Mockito.mock(net.blantz.airouter.service.ImageCaptioner.class);
    org.mockito.Mockito.when(captioner.caption(org.mockito.ArgumentMatchers.any()))
        .thenReturn(java.util.Optional.empty());
    tool.setCaptioner(captioner);
    String empty = tool.generateImage("a bird");
    try {
      assertFalse(bare.contains("Caption:"));
      assertFalse(empty.contains("Caption:"));
    } finally {
      cleanupGenerated(bare);
      cleanupGenerated(empty);
    }
  }

  @Test
  @DisplayName("images go to image.dir when it is set (Ai-router#22)")
  void imagesGoToTheConfiguredFolder(@org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
    tool.setEnhancePrompt(false);
    stubGenerateOk();
    tool.setImageDir(dir.resolve("images").toString());

    String result = tool.generateImage("a mountain");

    String url = null;
    for (String line : result.split("\n")) {
      if (line.startsWith("URL:")) url = line.substring(4).strip();
    }
    assertTrue(
        Files.exists(dir.resolve("images").resolve(url.substring(url.lastIndexOf('/') + 1))));
  }
}
