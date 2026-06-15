package com.lantz.airouter.tools;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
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
    wireMock = new WireMockServer(WireMockConfiguration.options().dynamicPort());
    wireMock.start();
    baseUrl = "http://localhost:" + wireMock.port();
    tool = new GenerateImageTool();
    // Image-generation config
    ReflectionTestUtils.setField(tool, "imageUrl", baseUrl);
    ReflectionTestUtils.setField(tool, "imageModel", "flux-test");
    ReflectionTestUtils.setField(tool, "imageWidth", 0);
    ReflectionTestUtils.setField(tool, "imageHeight", 0);
    ReflectionTestUtils.setField(tool, "imageTimeout", "30s");
    ReflectionTestUtils.setField(tool, "routerBaseUrl", "http://router.test:8080");
    // Fast (enhancement) model config
    ReflectionTestUtils.setField(tool, "fastModelUrl", baseUrl);
    ReflectionTestUtils.setField(tool, "fastModelName", "qwen-test");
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

  @Test
  @DisplayName("enhancement ON: enhances prompt, writes PNG, returns URL + Original prompt line")
  void enhanceOnSuccess() throws Exception {
    ReflectionTestUtils.setField(tool, "enhancePrompt", true);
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
      // enhancement endpoint was actually called
      wireMock.verify(postRequestedFor(urlEqualTo("/api/chat")));
    } finally {
      cleanupGenerated(result);
    }
  }

  @Test
  @DisplayName("enhancement OFF: uses raw prompt, no /api/chat call, no Original prompt line")
  void enhanceOffSuccess() throws Exception {
    ReflectionTestUtils.setField(tool, "enhancePrompt", false);
    stubGenerateOk();

    String result = tool.generateImage("a dog on a beach");

    try {
      assertAll(
          () -> assertTrue(result.contains("Prompt: a dog on a beach")),
          () -> assertFalse(result.contains("Original prompt:")));
      // enhancement endpoint must NOT be hit when disabled
      wireMock.verify(0, postRequestedFor(urlEqualTo("/api/chat")));
    } finally {
      cleanupGenerated(result);
    }
  }

  @Test
  @DisplayName("enhancement falls back to original when chat returns non-200")
  void enhanceNon200FallsBack() throws Exception {
    ReflectionTestUtils.setField(tool, "enhancePrompt", true);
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
    ReflectionTestUtils.setField(tool, "enhancePrompt", true);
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
    ReflectionTestUtils.setField(tool, "enhancePrompt", true);
    ReflectionTestUtils.setField(tool, "fastModelUrl", "http://localhost:1");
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
    ReflectionTestUtils.setField(tool, "enhancePrompt", false);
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
    ReflectionTestUtils.setField(tool, "enhancePrompt", false);
    ReflectionTestUtils.setField(tool, "imageWidth", 512);
    ReflectionTestUtils.setField(tool, "imageHeight", 768);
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
    ReflectionTestUtils.setField(tool, "enhancePrompt", false);
    ReflectionTestUtils.setField(tool, "imageTimeout", "notanumbers");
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
    ReflectionTestUtils.setField(tool, "enhancePrompt", false);
    ReflectionTestUtils.setField(tool, "imageTimeout", null);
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
    ReflectionTestUtils.setField(tool, "enhancePrompt", false);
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
    ReflectionTestUtils.setField(tool, "enhancePrompt", false);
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
    ReflectionTestUtils.setField(tool, "enhancePrompt", false);
    ReflectionTestUtils.setField(tool, "imageUrl", "http://localhost:1");

    RuntimeException ex = assertThrows(RuntimeException.class, () -> tool.generateImage("a void"));
    assertTrue(ex.getMessage().contains("Image generation failed"));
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
  @DisplayName("includes only width when height is 0 (covers single-dimension branch)")
  void includesWidthOnly() throws Exception {
    ReflectionTestUtils.setField(tool, "enhancePrompt", false);
    ReflectionTestUtils.setField(tool, "imageWidth", 256);
    ReflectionTestUtils.setField(tool, "imageHeight", 0);
    stubGenerateOk();

    String result = tool.generateImage("a key");
    try {
      assertTrue(result.contains("Image generated successfully."));
      wireMock.verify(
          postRequestedFor(urlEqualTo("/api/generate"))
              .withRequestBody(matchingJsonPath("$.options.width", equalTo("256")))
              .withRequestBody(notMatching(".*\"height\".*")));
    } finally {
      cleanupGenerated(result);
    }
  }

  @Test
  @DisplayName("includes only height when width is 0 (covers single-dimension branch)")
  void includesHeightOnly() throws Exception {
    ReflectionTestUtils.setField(tool, "enhancePrompt", false);
    ReflectionTestUtils.setField(tool, "imageWidth", 0);
    ReflectionTestUtils.setField(tool, "imageHeight", 384);
    stubGenerateOk();

    String result = tool.generateImage("a lock");
    try {
      assertTrue(result.contains("Image generated successfully."));
      wireMock.verify(
          postRequestedFor(urlEqualTo("/api/generate"))
              .withRequestBody(matchingJsonPath("$.options.height", equalTo("384")))
              .withRequestBody(notMatching(".*\"width\".*")));
    } finally {
      cleanupGenerated(result);
    }
  }

  @Test
  @DisplayName("timeout ending in 's' but non-numeric is swallowed (NumberFormatException branch)")
  void timeoutEndsWithSButNonNumeric() throws Exception {
    ReflectionTestUtils.setField(tool, "enhancePrompt", false);
    ReflectionTestUtils.setField(tool, "imageTimeout", "xs");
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
    ReflectionTestUtils.setField(tool, "enhancePrompt", false);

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
  @DisplayName("duplicate request whose in-progress future failed wraps the error")
  void duplicateInProgressFailedFuture() {
    ReflectionTestUtils.setField(tool, "enhancePrompt", false);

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
    "show me a tutorial, false"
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
    ReflectionTestUtils.setField(tool, "enhancePrompt", false);
    stubGenerateOk();

    ArrayNode content = tool.generateImageContent("a teapot");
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
}
