package com.lantz.airouter.mealie;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Spring {@code @ConfigurationProperties} binding for all {@code mealie.*} entries in {@code
 * application.properties}.
 *
 * <p>Covers the Mealie instance connection, the Anthropic endpoint used to generate recipe JSON,
 * and the Whisper transcription service used for video/audio recipe imports.
 */
@ConfigurationProperties(prefix = "mealie")
public class MealieProperties {

  /** Creates the properties holder; Spring populates its fields via {@code mealie.*} binding. */
  public MealieProperties() {}

  private String baseUrl;
  private String token;
  private String anthropicUrl = "http://localhost:8080/v1/messages";
  private String anthropicApiKey;
  private String anthropicModel = "brainiac";
  private int anthropicMaxTokens = 2000;
  private String whisperBaseUrl;

  /**
   * Base URL of the Mealie instance.
   *
   * @return the configured Mealie base URL
   */
  public String getBaseUrl() {
    return baseUrl;
  }

  /**
   * Sets the base URL of the Mealie instance.
   *
   * @param baseUrl the Mealie base URL
   */
  public void setBaseUrl(String baseUrl) {
    this.baseUrl = baseUrl;
  }

  /**
   * API token used to authenticate against the Mealie instance.
   *
   * @return the configured Mealie API token
   */
  public String getToken() {
    return token;
  }

  /**
   * Sets the API token used to authenticate against the Mealie instance.
   *
   * @param token the Mealie API token
   */
  public void setToken(String token) {
    this.token = token;
  }

  /**
   * URL of the Anthropic-compatible endpoint used to generate recipe JSON.
   *
   * @return the configured Anthropic endpoint URL
   */
  public String getAnthropicUrl() {
    return anthropicUrl;
  }

  /**
   * Sets the URL of the Anthropic-compatible endpoint used to generate recipe JSON.
   *
   * @param anthropicUrl the Anthropic endpoint URL
   */
  public void setAnthropicUrl(String anthropicUrl) {
    this.anthropicUrl = anthropicUrl;
  }

  /**
   * API key sent as the {@code x-api-key} header when calling the Anthropic endpoint.
   *
   * @return the configured Anthropic API key
   */
  public String getAnthropicApiKey() {
    return anthropicApiKey;
  }

  /**
   * Sets the API key sent as the {@code x-api-key} header when calling the Anthropic endpoint.
   *
   * @param anthropicApiKey the Anthropic API key
   */
  public void setAnthropicApiKey(String anthropicApiKey) {
    this.anthropicApiKey = anthropicApiKey;
  }

  /**
   * Model name (or router alias, e.g. {@code "brainiac"}) used for recipe generation.
   *
   * @return the configured Anthropic model name or router alias
   */
  public String getAnthropicModel() {
    return anthropicModel;
  }

  /**
   * Sets the model name (or router alias) used for recipe generation.
   *
   * @param anthropicModel the Anthropic model name or router alias
   */
  public void setAnthropicModel(String anthropicModel) {
    this.anthropicModel = anthropicModel;
  }

  /**
   * Maximum tokens requested per recipe-generation call.
   *
   * @return the configured max-tokens value
   */
  public int getAnthropicMaxTokens() {
    return anthropicMaxTokens;
  }

  /**
   * Sets the maximum tokens requested per recipe-generation call.
   *
   * @param anthropicMaxTokens the max-tokens value
   */
  public void setAnthropicMaxTokens(int anthropicMaxTokens) {
    this.anthropicMaxTokens = anthropicMaxTokens;
  }

  /**
   * Base URL of the Whisper ASR webservice used to transcribe recipe videos/audio.
   *
   * @return the configured Whisper base URL
   */
  public String getWhisperBaseUrl() {
    return whisperBaseUrl;
  }

  /**
   * Sets the base URL of the Whisper ASR webservice used to transcribe recipe videos/audio.
   *
   * @param whisperBaseUrl the Whisper base URL
   */
  public void setWhisperBaseUrl(String whisperBaseUrl) {
    this.whisperBaseUrl = whisperBaseUrl;
  }
}
