package com.lantz.airouter.mealie;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Spring {@code @ConfigurationProperties} binding for all {@code mealie.*} entries in {@code
 * application.properties}.
 *
 * <p>Covers the Mealie instance connection, the Anthropic endpoint used to generate recipe JSON,
 * the Whisper transcription service used for video/audio recipe imports, and the {@code yt-dlp}
 * tool used to download recipe videos from social-media links, and the {@code ffmpeg} +
 * vision-model settings used to read on-screen text from video frames.
 */
@ConfigurationProperties(prefix = "mealie")
// One flat binding per mealie.* key; splitting it would only scatter the config.
@SuppressWarnings("PMD.TooManyFields")
public class MealieProperties {

  /** Creates the properties holder; Spring populates its fields via {@code mealie.*} binding. */
  public MealieProperties() {}

  private String baseUrl;
  private String token;
  private String anthropicUrl = "http://localhost:8080/v1/messages";
  private String anthropicApiKey;
  private String anthropicModel = "brainiac";
  private int anthropicMaxTokens = 2000;
  private long anthropicTimeoutSeconds = 300;
  private String whisperBaseUrl;
  private String ytDlpPath = "yt-dlp";
  private long ytDlpTimeoutSeconds = 300;
  private String ffmpegPath = "ffmpeg";
  private long ffmpegTimeoutSeconds = 120;
  private String visionUrl = "http://localhost:8080/v1/chat/completions";
  private String visionModel = "vision";
  private long visionTimeoutSeconds = 180;
  private int maxFrames = 60;
  private int framesPerBatch = 10;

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
   * Maximum seconds to wait for a recipe-generation response. Long video transcripts sent to a
   * reasoning model can take several minutes.
   *
   * @return the configured recipe-generation timeout in seconds
   */
  public long getAnthropicTimeoutSeconds() {
    return anthropicTimeoutSeconds;
  }

  /**
   * Sets the maximum seconds to wait for a recipe-generation response.
   *
   * @param anthropicTimeoutSeconds the recipe-generation timeout in seconds
   */
  public void setAnthropicTimeoutSeconds(long anthropicTimeoutSeconds) {
    this.anthropicTimeoutSeconds = anthropicTimeoutSeconds;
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

  /**
   * Path to the {@code yt-dlp} executable used to download videos from links.
   *
   * @return the configured yt-dlp path
   */
  public String getYtDlpPath() {
    return ytDlpPath;
  }

  /**
   * Sets the path to the {@code yt-dlp} executable used to download videos from links.
   *
   * @param ytDlpPath the yt-dlp path
   */
  public void setYtDlpPath(String ytDlpPath) {
    this.ytDlpPath = ytDlpPath;
  }

  /**
   * Maximum seconds a single yt-dlp download may run before it is killed.
   *
   * @return the configured yt-dlp timeout in seconds
   */
  public long getYtDlpTimeoutSeconds() {
    return ytDlpTimeoutSeconds;
  }

  /**
   * Sets the maximum seconds a single yt-dlp download may run before it is killed.
   *
   * @param ytDlpTimeoutSeconds the yt-dlp timeout in seconds
   */
  public void setYtDlpTimeoutSeconds(long ytDlpTimeoutSeconds) {
    this.ytDlpTimeoutSeconds = ytDlpTimeoutSeconds;
  }

  /**
   * Path to the {@code ffmpeg} executable used to sample frames from recipe videos.
   *
   * @return the configured ffmpeg path
   */
  public String getFfmpegPath() {
    return ffmpegPath;
  }

  /**
   * Sets the path to the {@code ffmpeg} executable used to sample frames from recipe videos.
   *
   * @param ffmpegPath the ffmpeg path
   */
  public void setFfmpegPath(String ffmpegPath) {
    this.ffmpegPath = ffmpegPath;
  }

  /**
   * Maximum seconds a single ffmpeg run may take before it is killed.
   *
   * @return the configured ffmpeg timeout in seconds
   */
  public long getFfmpegTimeoutSeconds() {
    return ffmpegTimeoutSeconds;
  }

  /**
   * Sets the maximum seconds a single ffmpeg run may take before it is killed.
   *
   * @param ffmpegTimeoutSeconds the ffmpeg timeout in seconds
   */
  public void setFfmpegTimeoutSeconds(long ffmpegTimeoutSeconds) {
    this.ffmpegTimeoutSeconds = ffmpegTimeoutSeconds;
  }

  /**
   * URL of the OpenAI-compatible endpoint used to read on-screen text from video frames.
   *
   * @return the configured vision endpoint URL
   */
  public String getVisionUrl() {
    return visionUrl;
  }

  /**
   * Sets the uRL of the OpenAI-compatible endpoint used to read on-screen text from video frames.
   *
   * @param visionUrl the vision endpoint URL
   */
  public void setVisionUrl(String visionUrl) {
    this.visionUrl = visionUrl;
  }

  /**
   * Model name (or router alias) used to read video frames.
   *
   * @return the configured vision model name or router alias
   */
  public String getVisionModel() {
    return visionModel;
  }

  /**
   * Sets the model name (or router alias) used to read video frames.
   *
   * @param visionModel the vision model name or router alias
   */
  public void setVisionModel(String visionModel) {
    this.visionModel = visionModel;
  }

  /**
   * Maximum seconds to wait for one batch of frames from the vision model.
   *
   * @return the configured vision timeout in seconds
   */
  public long getVisionTimeoutSeconds() {
    return visionTimeoutSeconds;
  }

  /**
   * Sets the maximum seconds to wait for one batch of frames from the vision model.
   *
   * @param visionTimeoutSeconds the vision timeout in seconds
   */
  public void setVisionTimeoutSeconds(long visionTimeoutSeconds) {
    this.visionTimeoutSeconds = visionTimeoutSeconds;
  }

  /**
   * Maximum frames sampled from one video (at most one per second).
   *
   * @return the configured maximum frame count
   */
  public int getMaxFrames() {
    return maxFrames;
  }

  /**
   * Sets the maximum frames sampled from one video (at most one per second).
   *
   * @param maxFrames the maximum frame count
   */
  public void setMaxFrames(int maxFrames) {
    this.maxFrames = maxFrames;
  }

  /**
   * Frames sent to the vision model per request.
   *
   * @return the configured frames per vision request
   */
  public int getFramesPerBatch() {
    return framesPerBatch;
  }

  /**
   * Sets the frames sent to the vision model per request.
   *
   * @param framesPerBatch the frames per vision request
   */
  public void setFramesPerBatch(int framesPerBatch) {
    this.framesPerBatch = framesPerBatch;
  }
}
