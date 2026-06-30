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
}
