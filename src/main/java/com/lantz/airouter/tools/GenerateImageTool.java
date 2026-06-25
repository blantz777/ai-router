package com.lantz.airouter.tools;

import static com.lantz.airouter.utils.ClusterMcpTools.arg;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lantz.mcpserver.ToolExecutor;
import com.lantz.mcpserver.pojo.ToolParameter;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * MCP tool: {@code generate_image}.
 *
 * <p>Generates an image by calling Ollama's {@code /api/generate} endpoint directly
 * (OllamaImageModel is not available in langchain4j-ollama:1.0.0-beta1). The PNG is decoded from
 * the base64 {@code response} field and saved under {@link #IMAGE_DIR}.
 *
 * <p>Prompt enhancement uses the Subject-Context-Style framework via qwen2.5:7b (fastModel) before
 * dispatching to the image model. Controlled by {@code cluster.image.enhance-prompt}.
 *
 * <p>Concurrent duplicate requests (same normalized prompt) are deduplicated — the second caller
 * waits for the first generation to complete rather than launching a duplicate inference.
 */
@Component
@Order(1)
public class GenerateImageTool implements RouterTool {

  /** Required by Spring for {@code @Value} injection. */
  public GenerateImageTool() {}

  private static final String PROMPT = "prompt";
  private static final String CONTENT = "content";
  private static final String IMAGE = "image";

  @Override
  public String name() {
    return "generate_image";
  }

  @Override
  public String description() {
    return "Use this tool whenever the user asks you to generate, create, draw, paint, "
        + "produce, or visualise any image, picture, photo, illustration, artwork, or "
        + "other visual content. "
        + "This is the ONLY way to actually produce an image — do NOT describe what an "
        + "image would look like instead of calling this tool. "
        + "Generates a PNG image using a local AI image model and returns it inline. "
        + "Takes 15–90 seconds to complete.";
  }

  @Override
  public List<ToolParameter> parameters() {
    return List.of(
        new ToolParameter(
            PROMPT,
            "A detailed visual description of the image to generate: subject, style, "
                + "mood, lighting, colours, and composition. More detail produces better results."));
  }

  @Override
  public Predicate<String> matcher() {
    return GenerateImageTool::isImageRequest;
  }

  @Override
  public ToolExecutor executor() {
    return (args, key) -> generateImageContent(arg(args, PROMPT));
  }

  private static final Logger log = LoggerFactory.getLogger(GenerateImageTool.class);

  /** Where generated images are saved. Created on first use. */
  public static final Path IMAGE_DIR = Path.of("/tmp/ai-router-images");

  /**
   * System prompt for the Subject-Context-Style image prompt enhancement. Distilled from the SCS
   * framework (https://github.com/shinpr/mcp-image).
   */
  private static final String IMAGE_ENHANCE_SYSTEM =
      """
            You are an expert image prompt engineer. Rewrite the given prompt using the \
            Subject-Context-Style framework:

              SUBJECT — physical characteristics, actions, poses, expressions, \
            distinctive features
              CONTEXT — setting, background, spatial relationships, time of day, \
            weather, atmosphere, mood
              STYLE   — artistic or photographic approach, artist references, \
            camera details, focal length, aperture, lighting angle

            Rules:
            - Preserve the user's intent exactly. Only add unspecified visual details.
            - Positive descriptions only — describe what IS present, never what to exclude.
            - Be specific: "golden hour sunlight at 15° angle" not "nice lighting".
            - Return a single flowing paragraph. No bullet points, no preamble, \
            no explanation — just the enhanced prompt.
            - If the original prompt is already highly detailed, return it unchanged.
            """;

  /**
   * Deduplicates concurrent image generation requests with the same prompt. Claude Code sends
   * parallel requests; both hit isImageRequest() and would both generate an image. The second
   * caller waits for the first to finish and receives the same result rather than generating a
   * duplicate. Keys are normalized prompts; values are in-progress CompletableFutures.
   */
  private final ConcurrentHashMap<String, CompletableFuture<String>> inProgressImages =
      new ConcurrentHashMap<>();

  private final ObjectMapper mapper = new ObjectMapper();

  // ── Image generation config ───────────────────────────────────────────────
  @Value("${cluster.image.url}")
  private String imageUrl;

  @Value("${cluster.image.model}")
  private String imageModel;

  @Value("${cluster.image.width:0}")
  private int imageWidth;

  @Value("${cluster.image.height:0}")
  private int imageHeight;

  @Value("${cluster.image.timeout}")
  private String imageTimeout;

  @Value("${router.base-url:http://10.0.1.251:8080}")
  private String routerBaseUrl;

  // ── Fast model (used for prompt enhancement) ──────────────────────────────
  @Value("${langchain4j.ollama.chat-model.base-url}")
  private String fastModelUrl;

  @Value("${langchain4j.ollama.chat-model.model-name}")
  private String fastModelName;

  @Value("${cluster.image.enhance-prompt:true}")
  private boolean enhancePrompt;

  /**
   * Generates a PNG image from the given prompt.
   *
   * @param prompt detailed visual description of the image to generate
   * @return multi-line result string containing the image URL, model, and prompt used
   * @throws IllegalArgumentException if {@code prompt} is blank
   * @throws RuntimeException if the HTTP call fails or Ollama returns no image data
   */
  public String generateImage(String prompt) {

    if (prompt == null || prompt.isBlank()) {
      throw new IllegalArgumentException("A non-empty image description is required.");
    }

    String key = prompt.toLowerCase().strip();
    CompletableFuture<String> existing = inProgressImages.get(key);
    if (existing != null) {
      log.info(
          "GenerateImageTool.generateImage: duplicate request for '{}' — waiting for in-progress result",
          prompt);
      try {
        return existing.get();
      } catch (Exception e) {
        throw new RuntimeException("Image generation failed: " + e.getMessage(), e);
      }
    }

    CompletableFuture<String> future = new CompletableFuture<>();
    inProgressImages.put(key, future);

    try {
      final String enhancedPrompt = preparePrompt(prompt);
      final String generatedUrl =
          callOllamaAndSavePng(buildImageRequestBody(enhancedPrompt), parseTimeoutSeconds());

      final String result =
          "Image generated successfully.\n"
              + "URL:    "
              + generatedUrl
              + "\n"
              + "Model:  "
              + imageModel
              + "\n"
              + "Prompt: "
              + enhancedPrompt
              + (enhancedPrompt.equals(prompt) ? "" : "\nOriginal prompt: " + prompt);

      future.complete(result);
      inProgressImages.remove(key);
      return result;

    } catch (IOException | InterruptedException e) {
      Thread.currentThread().interrupt();
      RuntimeException ex = new RuntimeException("Image generation failed: " + e.getMessage(), e);
      future.completeExceptionally(ex);
      inProgressImages.remove(key);
      throw ex;
    }
  }

  private String preparePrompt(final String prompt) {
    if (!enhancePrompt) {
      log.info(
          "GenerateImageTool.generateImage: model='{}' prompt='{}' (enhancement disabled)",
          imageModel,
          prompt);
      return prompt;
    }
    log.info("GenerateImageTool.generateImage: enhancing prompt — original='{}'", prompt);
    final String enhanced = enhanceImagePrompt(prompt);
    log.info("GenerateImageTool.generateImage: enhanced prompt — result='{}'", enhanced);
    log.info(
        "GenerateImageTool.generateImage: sending to model='{}' ({})",
        imageModel,
        enhanced.equals(prompt) ? "unchanged" : "enhanced");
    return enhanced;
  }

  private ObjectNode buildImageRequestBody(final String prompt) {
    final ObjectNode body = mapper.createObjectNode();
    body.put("model", imageModel);
    body.put(PROMPT, prompt);
    body.put("stream", false);
    if (imageWidth > 0 || imageHeight > 0) {
      final ObjectNode options = body.putObject("options");
      if (imageWidth > 0) options.put("width", imageWidth);
      if (imageHeight > 0) options.put("height", imageHeight);
    }
    return body;
  }

  private long parseTimeoutSeconds() {
    if (imageTimeout != null && imageTimeout.endsWith("s")) {
      try {
        return Long.parseLong(imageTimeout.substring(0, imageTimeout.length() - 1));
      } catch (NumberFormatException ignored) {
        // then use default
      }
    }
    return 300;
  }

  private String callOllamaAndSavePng(final ObjectNode requestBody, final long timeoutSecs)
      throws IOException, InterruptedException {
    final HttpClient client =
        HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .version(java.net.http.HttpClient.Version.HTTP_1_1)
            .build();
    final HttpRequest request =
        HttpRequest.newBuilder()
            .uri(URI.create(imageUrl + "/api/generate"))
            .header("Content-Type", "application/json; charset=utf-8")
            .timeout(Duration.ofSeconds(timeoutSecs))
            .POST(
                HttpRequest.BodyPublishers.ofString(
                    mapper.writeValueAsString(requestBody),
                    java.nio.charset.StandardCharsets.UTF_8))
            .build();

    final HttpResponse<String> httpResponse =
        client.send(request, HttpResponse.BodyHandlers.ofString());
    if (httpResponse.statusCode() != 200) {
      throw new IllegalStateException(
          "Ollama returned HTTP " + httpResponse.statusCode() + ": " + httpResponse.body());
    }

    final JsonNode responseJson = mapper.readTree(httpResponse.body());
    // Image-generation models return base64 data in the "image" field.
    // Text-completion models use "response". Check "image" first.
    String base64Data = responseJson.path(IMAGE).asText("").strip();
    if (base64Data.isEmpty()) base64Data = responseJson.path("response").asText("").strip();
    if (base64Data.isEmpty()) {
      throw new IllegalStateException(
          "Ollama returned no image data in the 'image' or 'response' field. Ensure '"
              + imageModel
              + "' is an image-generation model: ollama pull "
              + imageModel);
    }
    if (base64Data.contains(",")) base64Data = base64Data.substring(base64Data.indexOf(',') + 1);

    Files.createDirectories(IMAGE_DIR);
    final String filename = "generated_" + UUID.randomUUID() + ".png";
    final Path outPath = IMAGE_DIR.resolve(filename);
    Files.write(outPath, Base64.getDecoder().decode(base64Data));

    final String url = routerBaseUrl.stripTrailing() + "/images/" + filename;
    log.info(
        "GenerateImageTool.generateImage: saved {} bytes → {}", outPath.toFile().length(), url);
    return url;
  }

  /**
   * Enhances a bare image prompt using the Subject-Context-Style framework via qwen2.5:7b
   * (fastModel). Returns the original prompt unchanged on any failure.
   */
  private String enhanceImagePrompt(String rawPrompt) {
    try {
      ObjectNode sysMsg =
          mapper.createObjectNode().put("role", "system").put(CONTENT, IMAGE_ENHANCE_SYSTEM);
      ObjectNode userMsg = mapper.createObjectNode().put("role", "user").put(CONTENT, rawPrompt);
      ObjectNode body = mapper.createObjectNode();
      body.put("model", fastModelName);
      body.set("messages", mapper.createArrayNode().add(sysMsg).add(userMsg));
      body.put("stream", false);
      body.putObject("options").put("num_ctx", 2048).put("num_predict", 256);

      HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
      HttpRequest request =
          HttpRequest.newBuilder()
              .uri(URI.create(fastModelUrl + "/api/chat"))
              .header("Content-Type", "application/json")
              .timeout(Duration.ofSeconds(30))
              .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)))
              .build();

      HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
      if (response.statusCode() != 200) {
        log.warn(
            "GenerateImageTool.enhanceImagePrompt: Ollama returned {} — using original",
            response.statusCode());
        return rawPrompt;
      }

      String enhanced =
          mapper.readTree(response.body()).path("message").path(CONTENT).asText("").strip();
      return enhanced.isEmpty() ? rawPrompt : enhanced;

    } catch (Exception e) {
      log.warn(
          "GenerateImageTool.enhanceImagePrompt: failed ({}) — using original", e.getMessage());
      return rawPrompt;
    }
  }

  /**
   * Generates an image and returns an MCP content array containing a text result block followed by
   * an inline base64 image block (for clients that support image rendering).
   *
   * <p>This is the executor entry point called by the {@code generate_image} MCP tool definition.
   * It calls {@link #generateImage(String)} for the actual generation and wraps the result in the
   * multi-part MCP content format required by the protocol layer.
   *
   * @param prompt detailed visual description of the image to generate
   * @return MCP content array: {@code [{type:"text", text:…}, {type:"image", data:…, mimeType:…}]}
   * @throws Exception if generation or file I/O fails
   */
  public ArrayNode generateImageContent(final String prompt) throws Exception {
    final String result = generateImage(prompt);

    String imageUrl2 = "";
    for (final String line : result.split("\n")) {
      if (line.startsWith("URL:")) {
        imageUrl2 = line.substring(4).strip();
        break;
      }
    }

    final JsonNodeFactory f = JsonNodeFactory.instance;
    final ArrayNode content = f.arrayNode();
    content.add(f.objectNode().put("type", "text").put("text", result));

    if (!imageUrl2.isBlank()) {
      final String filename = imageUrl2.substring(imageUrl2.lastIndexOf('/') + 1);
      final Path imagePath = IMAGE_DIR.resolve(filename);
      if (Files.exists(imagePath)) {
        final String base64 = Base64.getEncoder().encodeToString(Files.readAllBytes(imagePath));
        content.add(
            f.objectNode().put("type", IMAGE).put("data", base64).put("mimeType", "image/png"));
      }
    }
    return content;
  }

  /**
   * Returns {@code true} if the prompt appears to be an image-generation request (requires both an
   * action verb and an image-type noun).
   *
   * @param prompt the user prompt to test
   * @return {@code true} if the prompt is an image-generation request
   */
  public static boolean isImageRequest(final String prompt) {
    if (prompt == null || prompt.isBlank()) return false;
    final String lower = prompt.toLowerCase();
    final boolean hasVerb =
        lower.contains("generate")
            || lower.contains("create")
            || lower.contains("draw")
            || lower.contains("make")
            || lower.contains("paint")
            || lower.contains("render")
            || lower.contains("produce");
    final boolean hasNoun =
        lower.contains(IMAGE)
            || lower.contains("picture")
            || lower.contains("photo")
            || lower.contains("photograph")
            || lower.contains("illustration")
            || lower.contains("artwork")
            || lower.contains("painting")
            || lower.contains("drawing")
            || lower.contains("portrait")
            || lower.contains("landscape");
    return hasVerb && hasNoun;
  }
}
