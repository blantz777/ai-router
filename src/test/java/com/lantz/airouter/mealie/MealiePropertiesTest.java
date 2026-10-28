package com.lantz.airouter.mealie;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("MealieProperties")
class MealiePropertiesTest {

  @Test
  @DisplayName("default anthropicUrl is localhost router")
  void defaultAnthropicUrl() {
    assertEquals("http://localhost:8080/v1/messages", new MealieProperties().getAnthropicUrl());
  }

  @Test
  @DisplayName("anthropicUrl getter/setter round-trips")
  void anthropicUrl() {
    MealieProperties props = new MealieProperties();
    props.setAnthropicUrl("http://other:9090/v1/messages");
    assertEquals("http://other:9090/v1/messages", props.getAnthropicUrl());
  }

  @Test
  @DisplayName("default anthropicModel is brainiac")
  void defaultAnthropicModel() {
    assertEquals("brainiac", new MealieProperties().getAnthropicModel());
  }

  @Test
  @DisplayName("default anthropicMaxTokens is 2000")
  void defaultAnthropicMaxTokens() {
    assertEquals(2000, new MealieProperties().getAnthropicMaxTokens());
  }

  @Test
  @DisplayName("baseUrl getter/setter round-trips")
  void baseUrl() {
    MealieProperties props = new MealieProperties();
    props.setBaseUrl("http://mealie.local");
    assertEquals("http://mealie.local", props.getBaseUrl());
  }

  @Test
  @DisplayName("token getter/setter round-trips")
  void token() {
    MealieProperties props = new MealieProperties();
    props.setToken("my-token");
    assertEquals("my-token", props.getToken());
  }

  @Test
  @DisplayName("anthropicApiKey getter/setter round-trips")
  void anthropicApiKey() {
    MealieProperties props = new MealieProperties();
    props.setAnthropicApiKey("sk-test");
    assertEquals("sk-test", props.getAnthropicApiKey());
  }

  @Test
  @DisplayName("anthropicModel getter/setter round-trips")
  void anthropicModel() {
    MealieProperties props = new MealieProperties();
    props.setAnthropicModel("claude-opus-4-5");
    assertEquals("claude-opus-4-5", props.getAnthropicModel());
  }

  @Test
  @DisplayName("anthropicMaxTokens getter/setter round-trips")
  void anthropicMaxTokens() {
    MealieProperties props = new MealieProperties();
    props.setAnthropicMaxTokens(4096);
    assertEquals(4096, props.getAnthropicMaxTokens());
  }

  @Test
  @DisplayName("ytDlpPath defaults to yt-dlp and round-trips")
  void ytDlpPath() {
    MealieProperties props = new MealieProperties();
    assertEquals("yt-dlp", props.getYtDlpPath());
    props.setYtDlpPath("/opt/homebrew/bin/yt-dlp");
    assertEquals("/opt/homebrew/bin/yt-dlp", props.getYtDlpPath());
  }

  @Test
  @DisplayName("ytDlpTimeoutSeconds defaults to 300 and round-trips")
  void ytDlpTimeoutSeconds() {
    MealieProperties props = new MealieProperties();
    assertEquals(300, props.getYtDlpTimeoutSeconds());
    props.setYtDlpTimeoutSeconds(60);
    assertEquals(60, props.getYtDlpTimeoutSeconds());
  }

  @Test
  @DisplayName("anthropicTimeoutSeconds defaults to 300 and round-trips")
  void anthropicTimeoutSeconds() {
    MealieProperties props = new MealieProperties();
    assertEquals(300, props.getAnthropicTimeoutSeconds());
    props.setAnthropicTimeoutSeconds(600);
    assertEquals(600, props.getAnthropicTimeoutSeconds());
  }

  @Test
  @DisplayName("frame/vision properties have sensible defaults and round-trip")
  void frameAndVisionProperties() {
    MealieProperties props = new MealieProperties();
    assertEquals("ffmpeg", props.getFfmpegPath());
    assertEquals(120, props.getFfmpegTimeoutSeconds());
    assertEquals("http://localhost:8080/v1/chat/completions", props.getVisionUrl());
    assertEquals("vision", props.getVisionModel());
    assertEquals(180, props.getVisionTimeoutSeconds());
    assertEquals(60, props.getMaxFrames());
    assertEquals(10, props.getFramesPerBatch());

    props.setFfmpegPath("/opt/homebrew/bin/ffmpeg");
    props.setFfmpegTimeoutSeconds(30);
    props.setVisionUrl("http://x/v1/chat/completions");
    props.setVisionModel("qwen");
    props.setVisionTimeoutSeconds(60);
    props.setMaxFrames(20);
    props.setFramesPerBatch(5);
    assertEquals("/opt/homebrew/bin/ffmpeg", props.getFfmpegPath());
    assertEquals(30, props.getFfmpegTimeoutSeconds());
    assertEquals("http://x/v1/chat/completions", props.getVisionUrl());
    assertEquals("qwen", props.getVisionModel());
    assertEquals(60, props.getVisionTimeoutSeconds());
    assertEquals(20, props.getMaxFrames());
    assertEquals(5, props.getFramesPerBatch());
  }
}
