package com.lantz.airouter.mealie;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "mealie")
public class MealieProperties {
  private String baseUrl;
  private String token;
  private String anthropicUrl = "http://localhost:8080/v1/messages";
  private String anthropicApiKey;
  private String anthropicModel = "brainiac";
  private int anthropicMaxTokens = 2000;
  private String whisperBaseUrl;

  public String getBaseUrl() {
    return baseUrl;
  }

  public void setBaseUrl(String baseUrl) {
    this.baseUrl = baseUrl;
  }

  public String getToken() {
    return token;
  }

  public void setToken(String token) {
    this.token = token;
  }

  public String getAnthropicUrl() {
    return anthropicUrl;
  }

  public void setAnthropicUrl(String anthropicUrl) {
    this.anthropicUrl = anthropicUrl;
  }

  public String getAnthropicApiKey() {
    return anthropicApiKey;
  }

  public void setAnthropicApiKey(String anthropicApiKey) {
    this.anthropicApiKey = anthropicApiKey;
  }

  public String getAnthropicModel() {
    return anthropicModel;
  }

  public void setAnthropicModel(String anthropicModel) {
    this.anthropicModel = anthropicModel;
  }

  public int getAnthropicMaxTokens() {
    return anthropicMaxTokens;
  }

  public void setAnthropicMaxTokens(int anthropicMaxTokens) {
    this.anthropicMaxTokens = anthropicMaxTokens;
  }

  public String getWhisperBaseUrl() {
    return whisperBaseUrl;
  }

  public void setWhisperBaseUrl(String whisperBaseUrl) {
    this.whisperBaseUrl = whisperBaseUrl;
  }
}
