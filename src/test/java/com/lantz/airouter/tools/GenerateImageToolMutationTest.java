package com.lantz.airouter.tools;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.matchingJsonPath;
import static com.github.tomakehurst.wiremock.client.WireMock.notMatching;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.lantz.airouter.TestNet.LOOPBACK;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

class GenerateImageToolMutationTest {

  private static final String PNG_BASE64 =
      "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAAC0lEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==";

  @TempDir Path dir;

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
    tool.setImageUrl(baseUrl);
    tool.setImageModel("flux-test");
    tool.setImageTimeout("30s");
    tool.setRouterBaseUrl("http://router.test:8080");
    tool.setAllowedUrls(List.of(baseUrl, "https://" + LOOPBACK + ":" + wireMock.port()));
    tool.setFastModelUrl(baseUrl);
    tool.setFastModelName("qwen-test");
    tool.setEnhancePrompt(false);
    tool.setImageDir(dir.toString());
  }

  @AfterEach
  void tearDown() {
    Thread.interrupted();
    wireMock.stop();
  }

  private void stubGenerateOk() {
    wireMock.stubFor(
        post(urlEqualTo("/api/generate"))
            .willReturn(
                aResponse().withStatus(200).withBody("{\"image\":\"" + PNG_BASE64 + "\"}")));
  }

  private void stubGenerateSlow(final int delayMillis) {
    wireMock.stubFor(
        post(urlEqualTo("/api/generate"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withBody("{\"image\":\"" + PNG_BASE64 + "\"}")
                    .withFixedDelay(delayMillis)));
  }

  @SuppressWarnings("unchecked")
  private ConcurrentHashMap<String, CompletableFuture<String>> inProgress() {
    return (ConcurrentHashMap<String, CompletableFuture<String>>)
        ReflectionTestUtils.getField(tool, "inProgressImages");
  }

  @Test
  void metadata() {
    assertThat(tool.name()).isEqualTo("generate_image");
    assertThat(tool.description()).startsWith("Use this tool whenever the user asks");
    assertThat(tool.matcher().test("draw a picture")).isTrue();
    assertThat(tool.matcher().test("hello")).isFalse();
  }

  @Test
  void plainRequestBodyHasNoImagesOrOptionsAndResultEndsWithPrompt() {
    stubGenerateOk();
    String result = tool.generateImage("a red barn");
    assertThat(result).endsWith("\nPrompt: a red barn");
    wireMock.verify(
        postRequestedFor(urlEqualTo("/api/generate"))
            .withRequestBody(notMatching(".*images.*"))
            .withRequestBody(notMatching(".*options.*")));
  }

  @Test
  void widthOnlyOptionsHasJustWidth() {
    tool.setImageWidth(1);
    stubGenerateOk();
    tool.generateImage("a tiny barn");
    wireMock.verify(
        postRequestedFor(urlEqualTo("/api/generate"))
            .withRequestBody(matchingJsonPath("$.options.width", equalTo("1"))));
  }

  @Test
  void heightOnlyOptionsHasJustHeight() {
    tool.setImageHeight(1);
    stubGenerateOk();
    tool.generateImage("a short barn");
    wireMock.verify(
        postRequestedFor(urlEqualTo("/api/generate"))
            .withRequestBody(matchingJsonPath("$.options.height", equalTo("1"))));
  }

  @Test
  void sourceImageBytesAreSentBase64() {
    wireMock.stubFor(
        get(urlEqualTo("/src.png"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", "image/png")
                    .withBody(Base64.getDecoder().decode(PNG_BASE64))));
    stubGenerateOk();
    tool.generateImage("change it", null, baseUrl + "/src.png");
    wireMock.verify(
        postRequestedFor(urlEqualTo("/api/generate"))
            .withRequestBody(matchingJsonPath("$.images[0]", equalTo(PNG_BASE64))));
  }

  @Test
  void sourceImageOfExactlyTheCapIsAccepted() {
    byte[] max = new byte[20 * 1024 * 1024];
    wireMock.stubFor(
        get(urlEqualTo("/max.png"))
            .willReturn(
                aResponse().withStatus(200).withHeader("Content-Type", "image/png").withBody(max)));
    stubGenerateOk();
    assertThat(tool.generateImage("change it", null, baseUrl + "/max.png"))
        .startsWith("Image generated successfully.");
  }

  @Test
  void httpsSourceIsFetchedNotRejectedForScheme() {
    String url = "https://" + LOOPBACK + ":" + wireMock.port() + "/x.png";
    assertThatThrownBy(() -> tool.generateImage("x", url, null))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("Could not fetch image URL");
  }

  @Test
  void interruptedSourceFetchKeepsInterruptFlag() {
    wireMock.stubFor(
        get(urlEqualTo("/slow.png"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", "image/png")
                    .withBody(Base64.getDecoder().decode(PNG_BASE64))
                    .withFixedDelay(2000)));
    Thread.currentThread().interrupt();
    assertThatThrownBy(() -> tool.generateImage("x", baseUrl + "/slow.png", null))
        .hasMessageContaining("Could not fetch image URL");
    assertThat(Thread.interrupted()).isTrue();
  }

  @Test
  void ioFailureRestoresInterruptFlag() {
    tool.setImageUrl("http://localhost:1");
    assertThatThrownBy(() -> tool.generateImage("a void"))
        .hasMessageContaining("Image generation failed");
    assertThat(Thread.interrupted()).isTrue();
  }

  @Test
  void sourceUrlIsPartOfDedupKey() {
    stubGenerateOk();
    wireMock.stubFor(
        get(urlEqualTo("/r.png"))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", "image/png")
                    .withBody(Base64.getDecoder().decode(PNG_BASE64))));
    inProgress().put("a fox", CompletableFuture.completedFuture("plain-cached"));
    String result = tool.generateImage("a fox", baseUrl + "/r.png", null);
    assertThat(result).isNotEqualTo("plain-cached").contains("Reference: " + baseUrl + "/r.png");
  }

  @Test
  void timeoutSecondsAreHonoured() {
    tool.setImageTimeout("1s");
    stubGenerateSlow(1500);
    assertThatThrownBy(() -> tool.generateImage("a slow barn"))
        .hasMessageContaining("Image generation failed");
  }

  @Test
  void timeoutWithoutSuffixUsesDefault() {
    tool.setImageTimeout("15");
    stubGenerateSlow(1500);
    assertThat(tool.generateImage("a patient barn")).startsWith("Image generated successfully.");
  }

  @Test
  void contentWithoutUrlLineHasOnlyText() throws Exception {
    inProgress().put("cached", CompletableFuture.completedFuture("no link here"));
    ArrayNode out = tool.generateImageContent("cached", null, null);
    assertThat(out).hasSize(1);
    assertThat(out.get(0).path("text").asText()).isEqualTo("no link here");
  }

  @Test
  void contentWithMissingFileHasOnlyText() throws Exception {
    inProgress()
        .put("gone", CompletableFuture.completedFuture("URL: http://r.test/images/missing.png"));
    ArrayNode out = tool.generateImageContent("gone", null, null);
    assertThat(out).hasSize(1);
    assertThat(Files.exists(dir.resolve("missing.png"))).isFalse();
  }

  @Test
  void nounWithoutVerbIsNotAnImageRequest() {
    assertThat(GenerateImageTool.isImageRequest("I love this picture")).isFalse();
    assertThat(GenerateImageTool.isImageRequest("[[EDIT_IMAGE_URL:http://x/y.png]] darker"))
        .isTrue();
  }
}
