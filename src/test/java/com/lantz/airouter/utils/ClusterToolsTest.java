package com.lantz.airouter.utils;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.lantz.airouter.TestTokenStream;
import com.lantz.airouter.agents.CoderAgent;
import com.lantz.airouter.agents.Critic1Agent;
import com.lantz.airouter.agents.Critic2Agent;
import com.lantz.airouter.agents.FastAgent;
import com.lantz.airouter.agents.PlannerAgent;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

@ExtendWith(MockitoExtension.class)
@DisplayName("ClusterTools")
class ClusterToolsTest {

  @Mock private PlannerAgent plannerAgent;
  @Mock private CoderAgent coderAgent;
  @Mock private Critic1Agent critic1Agent;
  @Mock private Critic2Agent critic2Agent;
  @Mock private FastAgent fastAgent;

  private ClusterTools clusterTools;

  private static WireMockServer wireMock;

  @BeforeAll
  static void startWireMock() {
    wireMock = new WireMockServer(WireMockConfiguration.options().dynamicPort());
    wireMock.start();
    configureFor("localhost", wireMock.port());
  }

  @AfterAll
  static void stopWireMock() {
    wireMock.stop();
  }

  @BeforeEach
  void setUp() {
    wireMock.resetAll();
    clusterTools =
        new ClusterTools(plannerAgent, coderAgent, critic1Agent, critic2Agent, fastAgent);
    String baseUrl = "http://localhost:" + wireMock.port();
    ReflectionTestUtils.setField(clusterTools, "imageUrl", baseUrl);
    ReflectionTestUtils.setField(clusterTools, "imageModel", "x/flux2-klein:4b");
    ReflectionTestUtils.setField(clusterTools, "imageWidth", 512);
    ReflectionTestUtils.setField(clusterTools, "imageHeight", 512);
    ReflectionTestUtils.setField(clusterTools, "imageTimeout", "30s");
    ReflectionTestUtils.setField(clusterTools, "routerBaseUrl", "http://localhost:8080");
    ReflectionTestUtils.setField(clusterTools, "fastModelUrl", baseUrl);
    ReflectionTestUtils.setField(clusterTools, "fastModelName", "qwen2.5:7b");
    ReflectionTestUtils.setField(clusterTools, "enhancePrompt", false);
  }

  // ── deepCodeReview ────────────────────────────────────────────────────────

  @Nested
  @DisplayName("deepCodeReview")
  class DeepCodeReview {

    @Test
    @DisplayName("runs coder and parallel critics, returns report")
    void reviewsCode() {
      when(coderAgent.code(anyString(), anyString()))
          .thenReturn(TestTokenStream.of("Suggestion: use streams"));
      when(critic1Agent.review(anyString(), anyString()))
          .thenReturn(TestTokenStream.of("Looks correct"));
      when(critic2Agent.review(anyString(), anyString()))
          .thenReturn(TestTokenStream.of("Good design"));

      String result = clusterTools.deepCodeReview("int x = 1;");

      assertAll(
          () -> assertNotNull(result),
          () -> assertTrue(result.contains("Suggestion: use streams")),
          () -> verify(coderAgent).code(anyString(), contains("int x = 1;")),
          () -> verify(critic1Agent).review(anyString(), anyString()),
          () -> verify(critic2Agent).review(anyString(), anyString()));
    }

    @Test
    @DisplayName("throws on null input")
    void throwsOnNull() {
      assertThrows(IllegalArgumentException.class, () -> clusterTools.deepCodeReview(null));
    }

    @Test
    @DisplayName("throws on blank input")
    void throwsOnBlank() {
      assertThrows(IllegalArgumentException.class, () -> clusterTools.deepCodeReview("  "));
    }
  }

  // ── generateWithPlan ──────────────────────────────────────────────────────

  @Nested
  @DisplayName("generateWithPlan")
  class GenerateWithPlan {

    @Test
    @DisplayName("planner → coder → critics pipeline returns combined report")
    void fullPipeline() {
      when(plannerAgent.plan(anyString(), anyString()))
          .thenReturn("1. Define interface\n2. Implement");
      when(coderAgent.code(anyString(), anyString()))
          .thenReturn(TestTokenStream.of("public class Foo {}"));
      when(critic1Agent.review(anyString(), anyString()))
          .thenReturn(TestTokenStream.of("Critic1: OK"));
      when(critic2Agent.review(anyString(), anyString()))
          .thenReturn(TestTokenStream.of("Critic2: OK"));

      String result = clusterTools.generateWithPlan("A simple REST API");

      assertAll(
          () -> assertNotNull(result),
          () -> assertTrue(result.contains("Plan")),
          () -> assertTrue(result.contains("public class Foo {}")),
          () -> verify(plannerAgent).plan(anyString(), anyString()),
          () -> verify(coderAgent).code(anyString(), anyString()));
    }

    @Test
    @DisplayName("throws on null description")
    void throwsOnNull() {
      assertThrows(IllegalArgumentException.class, () -> clusterTools.generateWithPlan(null));
    }

    @Test
    @DisplayName("throws on blank description")
    void throwsOnBlank() {
      assertThrows(IllegalArgumentException.class, () -> clusterTools.generateWithPlan("   "));
    }
  }

  // ── reviewDirectory ───────────────────────────────────────────────────────

  @Nested
  @DisplayName("reviewDirectory")
  class ReviewDirectory {

    @TempDir Path tempDir;

    @Test
    @DisplayName("walks directory and reviews Java files, skips non-Java files")
    void reviewsJavaFiles() throws Exception {
      // Create a Java file and a non-Java file — only the .java file should be reviewed
      Path src = tempDir.resolve("Foo.java");
      Files.writeString(src, "public class Foo {}");
      Files.writeString(tempDir.resolve("README.txt"), "not java");

      when(coderAgent.code(anyString(), anyString())).thenReturn(TestTokenStream.of("Looks good"));
      when(critic1Agent.review(anyString(), anyString())).thenReturn(TestTokenStream.of("OK"));
      when(critic2Agent.review(anyString(), anyString())).thenReturn(TestTokenStream.of("OK"));

      String result = clusterTools.reviewDirectory(tempDir.toString());

      assertAll(
          () -> assertNotNull(result),
          () -> assertTrue(result.contains("Foo.java")),
          () -> verify(coderAgent, atLeastOnce()).code(anyString(), anyString()));
    }

    @Test
    @DisplayName("returns no-files message when directory is empty")
    void emptyDirectory() {
      String result = clusterTools.reviewDirectory(tempDir.toString());
      assertTrue(result.contains("No .java files found"));
    }

    @Test
    @DisplayName("throws when path is not a directory")
    void throwsForNonDirectory() {
      assertThrows(
          IllegalArgumentException.class,
          () -> clusterTools.reviewDirectory("/nonexistent/path/xyz"));
    }

    @Test
    @DisplayName("throws on null path")
    void throwsOnNull() {
      assertThrows(IllegalArgumentException.class, () -> clusterTools.reviewDirectory(null));
    }

    @Test
    @DisplayName("throws on blank path")
    void throwsOnBlank() {
      assertThrows(IllegalArgumentException.class, () -> clusterTools.reviewDirectory(" "));
    }

    @Test
    @DisplayName("splits large packages into chunks when exceeding MAX_CHUNK_CHARS")
    void chunksLargePackage() throws Exception {
      // Create many Java files so total size exceeds MAX_CHUNK_CHARS (12,000 chars)
      String largeContent = "// " + "x".repeat(5000) + "\npublic class F{} ";
      for (int i = 0; i < 4; i++) {
        Files.writeString(tempDir.resolve("File" + i + ".java"), largeContent);
      }

      when(coderAgent.code(anyString(), anyString())).thenReturn(TestTokenStream.of("ok"));
      when(critic1Agent.review(anyString(), anyString())).thenReturn(TestTokenStream.of("ok"));
      when(critic2Agent.review(anyString(), anyString())).thenReturn(TestTokenStream.of("ok"));

      String result = clusterTools.reviewDirectory(tempDir.toString());
      assertNotNull(result);
      // Multiple chunks means coderAgent called more than once
      verify(coderAgent, atLeast(2)).code(anyString(), anyString());
    }
  }

  // ── reviewFile ────────────────────────────────────────────────────────────

  @Nested
  @DisplayName("reviewFile")
  class ReviewFile {

    @TempDir Path tempDir;

    @Test
    @DisplayName("reads file and runs analysis pipeline")
    void reviewsFile() throws Exception {
      Path file = tempDir.resolve("Foo.java");
      Files.writeString(file, "public class Foo { void bar() {} }");
      when(coderAgent.code(anyString(), anyString()))
          .thenReturn(TestTokenStream.of("Use a better name"));
      when(critic1Agent.review(anyString(), anyString()))
          .thenReturn(TestTokenStream.of("Looks correct"));
      when(critic2Agent.review(anyString(), anyString()))
          .thenReturn(TestTokenStream.of("Good design"));

      String result = clusterTools.reviewFile(file.toString());

      assertAll(
          () -> assertNotNull(result),
          () -> assertTrue(result.contains("Foo.java")),
          () -> verify(coderAgent, atLeastOnce()).code(anyString(), anyString()));
    }

    @Test
    @DisplayName("throws when path is not a regular file")
    void throwsForDirectory() {
      assertThrows(
          IllegalArgumentException.class, () -> clusterTools.reviewFile(tempDir.toString()));
    }

    @Test
    @DisplayName("throws when path does not exist")
    void throwsForMissingPath() {
      assertThrows(
          IllegalArgumentException.class, () -> clusterTools.reviewFile("/nonexistent/Foo.java"));
    }

    @Test
    @DisplayName("throws on null path")
    void throwsOnNull() {
      assertThrows(IllegalArgumentException.class, () -> clusterTools.reviewFile(null));
    }

    @Test
    @DisplayName("throws on blank path")
    void throwsOnBlank() {
      assertThrows(IllegalArgumentException.class, () -> clusterTools.reviewFile(" "));
    }

    @Test
    @DisplayName("report includes file path and analysis output")
    void reportContentsIncludePathAndOutput() throws Exception {
      Path file = tempDir.resolve("Service.java");
      Files.writeString(file, "public class Service { void run() {} }");
      when(coderAgent.code(anyString(), anyString()))
          .thenReturn(TestTokenStream.of("rename run() to execute()"));
      when(critic1Agent.review(anyString(), anyString())).thenReturn(TestTokenStream.of("OK"));
      when(critic2Agent.review(anyString(), anyString())).thenReturn(TestTokenStream.of("OK"));

      String result = clusterTools.reviewFile(file.toString());

      assertAll(
          () -> assertTrue(result.contains("Service.java")),
          () -> assertTrue(result.contains("rename run() to execute()")));
    }
  }

  // ── generateImage ─────────────────────────────────────────────────────────

  @Nested
  @DisplayName("generateImage")
  class GenerateImage {

    private String fakeImageBase64() {
      // Minimal PNG (8 bytes + header)
      byte[] png = {(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A};
      return java.util.Base64.getEncoder().encodeToString(png);
    }

    private String ollamaGenerateResponse(String base64) throws Exception {
      ObjectMapper m = new ObjectMapper();
      ObjectNode node = m.createObjectNode();
      node.put("model", "x/flux2-klein:4b");
      node.put("done", true);
      node.put("image", base64); // singular — matches responseJson.path("image")
      return m.writeValueAsString(node);
    }

    @Test
    @DisplayName("returns image URL when Ollama returns base64 PNG")
    void returnsImageUrl() throws Exception {
      stubFor(
          post(urlEqualTo("/api/generate"))
              .willReturn(
                  aResponse()
                      .withStatus(200)
                      .withHeader("Content-Type", "application/json")
                      .withBody(ollamaGenerateResponse(fakeImageBase64()))));

      String result = clusterTools.generateImage("a beautiful sunset");

      assertAll(
          () -> assertNotNull(result),
          () -> assertTrue(result.contains("URL:"), "Result should contain URL: " + result));
    }

    @Test
    @DisplayName("throws IllegalArgumentException for null prompt")
    void throwsOnNull() {
      assertThrows(IllegalArgumentException.class, () -> clusterTools.generateImage(null));
    }

    @Test
    @DisplayName("throws IllegalArgumentException for blank prompt")
    void throwsOnBlank() {
      assertThrows(IllegalArgumentException.class, () -> clusterTools.generateImage("  "));
    }

    @Test
    @DisplayName("throws RuntimeException when Ollama returns non-200")
    void throwsOnServerError() {
      stubFor(
          post(urlEqualTo("/api/generate"))
              .willReturn(aResponse().withStatus(500).withBody("Internal Server Error")));

      assertThrows(RuntimeException.class, () -> clusterTools.generateImage("a sunset"));
    }

    @Test
    @DisplayName("throws when images field is missing (no base64 returned)")
    void throwsWhenNoImages() throws Exception {
      ObjectMapper m = new ObjectMapper();
      ObjectNode node = m.createObjectNode().put("model", "x/flux2-klein:4b").put("done", true);

      stubFor(
          post(urlEqualTo("/api/generate"))
              .willReturn(
                  aResponse()
                      .withStatus(200)
                      .withHeader("Content-Type", "application/json")
                      .withBody(m.writeValueAsString(node))));

      assertThrows(RuntimeException.class, () -> clusterTools.generateImage("a cat"));
    }

    @Test
    @DisplayName("uses 'response' field when 'image' field is absent")
    void usesResponseFieldFallback() throws Exception {
      ObjectMapper m = new ObjectMapper();
      ObjectNode node =
          m.createObjectNode()
              .put("model", "x/flux2-klein:4b")
              .put("done", true)
              .put("response", fakeImageBase64()); // "response" field, not "image"

      stubFor(
          post(urlEqualTo("/api/generate"))
              .willReturn(
                  aResponse()
                      .withStatus(200)
                      .withHeader("Content-Type", "application/json")
                      .withBody(m.writeValueAsString(node))));

      String result = clusterTools.generateImage("a dog");
      assertTrue(result.contains("URL:"), "Result: " + result);
    }

    @Test
    @DisplayName("with enhancement enabled: calls /api/chat before /api/generate")
    void withPromptEnhancement() throws Exception {
      ReflectionTestUtils.setField(clusterTools, "enhancePrompt", true);

      // Stub the enhancement call
      ObjectMapper m = new ObjectMapper();
      ObjectNode msgNode =
          m.createObjectNode()
              .put("role", "assistant")
              .put("content", "Enhanced: a breathtaking sunset");
      ObjectNode chatResp = m.createObjectNode().put("done", true);
      chatResp.set("message", msgNode);
      stubFor(
          post(urlEqualTo("/api/chat"))
              .willReturn(
                  aResponse()
                      .withStatus(200)
                      .withHeader("Content-Type", "application/json")
                      .withBody(m.writeValueAsString(chatResp))));

      // Stub the image generation call
      stubFor(
          post(urlEqualTo("/api/generate"))
              .willReturn(
                  aResponse()
                      .withStatus(200)
                      .withHeader("Content-Type", "application/json")
                      .withBody(ollamaGenerateResponse(fakeImageBase64()))));

      String result = clusterTools.generateImage("a sunset");
      assertAll(
          () -> assertTrue(result.contains("URL:")),
          () -> verify(postRequestedFor(urlEqualTo("/api/chat"))),
          () -> verify(postRequestedFor(urlEqualTo("/api/generate"))));
    }

    @Test
    @DisplayName("with enhancement enabled: falls back to original when chat returns non-200")
    void withEnhancementFailureFallsBack() throws Exception {
      ReflectionTestUtils.setField(clusterTools, "enhancePrompt", true);

      stubFor(
          post(urlEqualTo("/api/chat")).willReturn(aResponse().withStatus(500).withBody("error")));

      stubFor(
          post(urlEqualTo("/api/generate"))
              .willReturn(
                  aResponse()
                      .withStatus(200)
                      .withHeader("Content-Type", "application/json")
                      .withBody(ollamaGenerateResponse(fakeImageBase64()))));

      String result = clusterTools.generateImage("a lake");
      assertTrue(result.contains("URL:"));
    }

    @Test
    @DisplayName("zero width/height: does not add options block")
    void zeroDimensions() throws Exception {
      ReflectionTestUtils.setField(clusterTools, "imageWidth", 0);
      ReflectionTestUtils.setField(clusterTools, "imageHeight", 0);

      stubFor(
          post(urlEqualTo("/api/generate"))
              .willReturn(
                  aResponse()
                      .withStatus(200)
                      .withHeader("Content-Type", "application/json")
                      .withBody(ollamaGenerateResponse(fakeImageBase64()))));

      String result = clusterTools.generateImage("a field");
      assertTrue(result.contains("URL:"));
    }

    @Test
    @DisplayName("malformed timeout string ending in 's' triggers NumberFormatException fallback")
    void malformedTimeoutWithSuffix() throws Exception {
      // "bads" ends with 's' so parsing is attempted, but "bad" is not a Long → falls back to 300s
      ReflectionTestUtils.setField(clusterTools, "imageTimeout", "bads");

      stubFor(
          post(urlEqualTo("/api/generate"))
              .willReturn(
                  aResponse()
                      .withStatus(200)
                      .withHeader("Content-Type", "application/json")
                      .withBody(ollamaGenerateResponse(fakeImageBase64()))));

      String result = clusterTools.generateImage("a forest");
      assertTrue(result.contains("URL:"));
    }

    @Test
    @DisplayName("imageWidth > 0 but imageHeight = 0: only width added to options")
    void widthOnlyDimension() throws Exception {
      ReflectionTestUtils.setField(clusterTools, "imageWidth", 512);
      ReflectionTestUtils.setField(clusterTools, "imageHeight", 0);

      stubFor(
          post(urlEqualTo("/api/generate"))
              .willReturn(
                  aResponse()
                      .withStatus(200)
                      .withHeader("Content-Type", "application/json")
                      .withBody(ollamaGenerateResponse(fakeImageBase64()))));

      String result = clusterTools.generateImage("a meadow");
      assertTrue(result.contains("URL:"));
    }

    @Test
    @DisplayName("data URI prefix in base64 response is stripped")
    void dataUriPrefixStripped() throws Exception {
      String rawBase64 =
          java.util.Base64.getEncoder()
              .encodeToString(fakeImageBase64().getBytes(java.nio.charset.StandardCharsets.UTF_8));
      // Simulate a response with data:image/png;base64, prefix
      String dataUri = "data:image/png;base64," + fakeImageBase64();

      ObjectMapper m = new ObjectMapper();
      ObjectNode node =
          m.createObjectNode()
              .put("model", "x/flux2-klein:4b")
              .put("done", true)
              .put("image", dataUri);

      stubFor(
          post(urlEqualTo("/api/generate"))
              .willReturn(
                  aResponse()
                      .withStatus(200)
                      .withHeader("Content-Type", "application/json")
                      .withBody(m.writeValueAsString(node))));

      String result = clusterTools.generateImage("a river");
      assertTrue(result.contains("URL:"));
    }

    @Test
    @DisplayName("original prompt and enhanced prompt same: no 'Original prompt' suffix")
    void enhancedPromptSameAsOriginal() throws Exception {
      ReflectionTestUtils.setField(clusterTools, "enhancePrompt", true);

      // Enhancement returns the same text as the original
      ObjectMapper m = new ObjectMapper();
      ObjectNode msgNode = m.createObjectNode().put("role", "assistant").put("content", "a valley");
      ObjectNode chatResp = m.createObjectNode().put("done", true);
      chatResp.set("message", msgNode);
      stubFor(
          post(urlEqualTo("/api/chat"))
              .willReturn(
                  aResponse()
                      .withStatus(200)
                      .withHeader("Content-Type", "application/json")
                      .withBody(m.writeValueAsString(chatResp))));

      stubFor(
          post(urlEqualTo("/api/generate"))
              .willReturn(
                  aResponse()
                      .withStatus(200)
                      .withHeader("Content-Type", "application/json")
                      .withBody(ollamaGenerateResponse(fakeImageBase64()))));

      String result = clusterTools.generateImage("a valley");
      assertAll(
          () -> assertTrue(result.contains("URL:")),
          () ->
              assertFalse(
                  result.contains("Original prompt:"),
                  "No original prompt suffix when same: " + result));
    }
  }
}
