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

import static net.blantz.airouter.tools.ClusterMcpTools.arg;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import net.blantz.airouter.gate.NodeGate;
import net.blantz.airouter.gate.NodeGates;
import net.blantz.airouter.gate.Priority;
import net.blantz.airouter.utils.UrlGuard;
import net.blantz.appcommons.GuardedFetcher;
import net.blantz.mcp.api.ToolExecutor;
import net.blantz.mcp.api.ToolParameter;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * MCP tool: {@code generate_image}.
 *
 * <p>Generates an image by calling Ollama's {@code /api/generate} endpoint directly
 * (OllamaImageModel is not available in langchain4j-ollama:1.0.0-beta1). The PNG is decoded from
 * the base64 {@code response} field and saved under {@code image.dir}.
 *
 * <p>Prompt enhancement uses the Subject-Context-Style framework via the fast model before
 * dispatching to the image model. Controlled by {@code cluster.image.enhance-prompt}.
 *
 * <p>Two independent, mutually exclusive ways to condition generation on an existing image:
 *
 * <ul>
 *   <li>{@code reference_image_url} — an image (typically supplied by the user) used as visual
 *       inspiration for a NEW image. The prompt is still enhanced as usual — this is a fresh
 *       generation, just guided by a reference.
 *   <li>{@code edit_image_url} — a PREVIOUSLY GENERATED image that should be precisely modified.
 *       The prompt is treated as an exact edit instruction and is used as-is: enhancement is
 *       skipped, since the enhancer is text-only and has no way to know what's already in the
 *       picture — enhancing a differential instruction risks it inventing details that conflict
 *       with what should be left alone.
 * </ul>
 *
 * <p>Concurrent duplicate requests (same normalized prompt AND same source image, if any) are
 * deduplicated — the second caller waits for the first generation to complete rather than launching
 * a duplicate inference.
 */
@Component
@Order(1)
public class GenerateImageTool implements RouterTool {

  /** Required by Spring for {@code @Value} injection. */
  public GenerateImageTool() {}

  /** Describes each generated image for its alt text; none when not set. */
  private ImageCaptions captioner;

  /**
   * Sets the captioner whose sentence goes on the result's {@code Caption:} line.
   *
   * @param captioner the captioner
   */
  @Autowired(required = false)
  public void setCaptioner(final ImageCaptions captioner) {
    this.captioner = captioner;
  }

  /** The gates its Ollama calls wait in; none until Spring sets them. */
  private NodeGates nodeGates = NodeGates.ungated();

  /**
   * Makes each Ollama call (the image node, the fast model's prompt enhancement) wait for a slot.
   *
   * @param gates the gates
   */
  @Autowired(required = false)
  public void setNodeGates(final NodeGates gates) {
    this.nodeGates = gates;
  }

  private static final String PROMPT = "prompt";
  private static final String CONTENT = "content";
  private static final String IMAGE = "image";
  private static final String REFERENCE_IMAGE_URL = "reference_image_url";
  private static final String EDIT_IMAGE_URL = "edit_image_url";

  /**
   * Marker prefix used by the keyword auto-execute path (which has no real LLM deciding tool
   * arguments) to smuggle a derived "edit this previous image" URL through the single-string prompt
   * pipeline. {@code ToolCallSupport.withImageEdit} adds it and {@code
   * ToolCallSupport.buildToolArguments} strips it. Real MCP clients (Claude Code) never see or need
   * this — they pass {@code edit_image_url} directly as a normal tool argument, since the calling
   * model already has the prior image URL in its own context.
   */
  private static final String EDIT_MARKER_PREFIX = "[[EDIT_IMAGE_URL:";

  private static final long MAX_SOURCE_IMAGE_BYTES = 20L * 1024 * 1024; // 20 MB

  @Override
  public String name() {
    return "generate_image";
  }

  @Override
  public String description() {
    return "Use this tool whenever the user asks you to generate, create, draw, paint, "
        + "produce, or visualise any image, picture, photo, illustration, artwork, or "
        + "other visual content — or to modify/edit an image already produced in this "
        + "conversation. "
        + "This is the ONLY way to actually produce an image — do NOT describe what an "
        + "image would look like instead of calling this tool. "
        + "Generates a PNG image using a local AI image model and returns it inline. "
        + "Takes 15–90 seconds to complete. "
        + "If the user supplies a link to an image and wants something created using it as "
        + "a reference (style, subject, composition), pass that URL as reference_image_url. "
        + "If the user refers to an image this tool already produced earlier in the "
        + "conversation and wants a specific change (e.g. 'that image, but instead make the "
        + "sky darker'), pass its URL as edit_image_url instead — the prompt should then be "
        + "just the change to make, not a full re-description.";
  }

  @Override
  public List<ToolParameter> parameters() {
    return List.of(
        new ToolParameter(
            PROMPT,
            "A detailed visual description of the image to generate, or — when edit_image_url "
                + "is set — the precise change to make. More detail produces better results for "
                + "a fresh generation; for an edit, keep it to just the change."),
        new ToolParameter(
            REFERENCE_IMAGE_URL,
            "Optional URL to an existing image to use as visual inspiration or reference "
                + "(style, subject, composition) for a NEW image. The prompt is still enhanced "
                + "with additional descriptive detail as usual. Do not set this together with "
                + "edit_image_url.",
            true),
        new ToolParameter(
            EDIT_IMAGE_URL,
            "Optional URL to a PREVIOUSLY GENERATED image (from an earlier generate_image call "
                + "in this conversation) that should be precisely modified rather than replaced "
                + "with something new. The prompt is used as an exact edit instruction, without "
                + "automatic enhancement. Do not set this together with reference_image_url.",
            true));
  }

  @Override
  public Predicate<String> matcher() {
    return GenerateImageTool::isImageRequest;
  }

  @Override
  public ToolExecutor executor() {
    return (args, key) ->
        generateImageContent(
            arg(args, PROMPT),
            optionalArg(args, REFERENCE_IMAGE_URL),
            optionalArg(args, EDIT_IMAGE_URL));
  }

  private static @Nullable String optionalArg(final JsonNode args, final String name) {
    final String value = args.path(name).asText("").strip();
    return value.isEmpty() ? null : value;
  }

  private static final Logger log = LoggerFactory.getLogger(GenerateImageTool.class);

  /**
   * Where generated images are saved when {@code image.dir} isn't set (application.properties sets
   * it; this is for a bare start and the tests): a folder in the user's own temporary folder, not
   * the shared {@code /tmp} (Ai-router#43). Created on first use.
   */
  public static final Path IMAGE_DIR =
      Path.of(System.getProperty("java.io.tmpdir"), "ai-router-images");

  /** Where images are written: {@code image.dir}, the folder ImageController serves. */
  private Path imageDir = IMAGE_DIR;

  /**
   * Sets where generated images are written ({@code image.dir}, shared with ImageController).
   *
   * @param dir the folder
   */
  @Autowired(required = false)
  public void setImageDir(
      @Value("${image.dir:${java.io.tmpdir}/ai-router-images}") final String dir) {
    this.imageDir = Path.of(dir);
  }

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
   * Deduplicates concurrent image generation requests with the same prompt and source image. Claude
   * Code sends parallel requests; both hit isImageRequest() and would both generate an image. The
   * second caller waits for the first to finish and receives the same result rather than generating
   * a duplicate. Keys combine the normalized prompt with the source image URL (if any), so an edit
   * and a fresh generation with the same wording never collide.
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

  @Value("${router.base-url}")
  private String routerBaseUrl;

  /** LAN URL prefixes a source image may come from, shared with fetch_page (Ai-router#10). */
  private volatile List<String> allowedUrls = List.of();

  /** Fetches a source image: public addresses, the router's own images and the listed pages. */
  private final GuardedFetcher sources =
      UrlGuard.fetcher(MAX_SOURCE_IMAGE_BYTES, Duration.ofSeconds(30), this::allowedSources)
          .withHops(0);

  private List<String> allowedSources() {
    final List<String> allowed = new java.util.ArrayList<>(allowedUrls);
    allowed.add(routerBaseUrl.strip().replaceAll("/+$", "") + "/images/");
    return allowed;
  }

  /**
   * Sets the LAN URL prefixes a source image may come from.
   *
   * @param allowedUrls URL prefixes; empty allows only the router's own images
   */
  @Autowired(required = false)
  public void setAllowedUrls(@Value("${fetch-page.allowed-urls:}") final List<String> allowedUrls) {
    this.allowedUrls = List.copyOf(allowedUrls);
  }

  // ── Fast model (used for prompt enhancement) ──────────────────────────────
  @Value("${langchain4j.ollama.chat-model.base-url}")
  private String fastModelUrl;

  @Value("${langchain4j.ollama.chat-model.model-name}")
  private String fastModelName;

  // The fast model's context, as every other client of it sends (Ai-router#8: 2048 reloaded it).
  @Value("${ollama.stream.num-ctx:16384}")
  private int fastNumCtx;

  @Value("${cluster.image.enhance-prompt:true}")
  private boolean enhancePrompt;

  // Package-private setters for the @Value settings, so tests set them without reflection
  // (Ai-router#25).

  void setImageUrl(final String imageUrl) {
    this.imageUrl = imageUrl;
  }

  void setImageModel(final String imageModel) {
    this.imageModel = imageModel;
  }

  void setImageWidth(final int imageWidth) {
    this.imageWidth = imageWidth;
  }

  void setImageHeight(final int imageHeight) {
    this.imageHeight = imageHeight;
  }

  void setImageTimeout(final String imageTimeout) {
    this.imageTimeout = imageTimeout;
  }

  void setRouterBaseUrl(final String routerBaseUrl) {
    this.routerBaseUrl = routerBaseUrl;
  }

  void setFastModelUrl(final String fastModelUrl) {
    this.fastModelUrl = fastModelUrl;
  }

  void setFastModelName(final String fastModelName) {
    this.fastModelName = fastModelName;
  }

  void setFastNumCtx(final int fastNumCtx) {
    this.fastNumCtx = fastNumCtx;
  }

  void setEnhancePrompt(final boolean enhancePrompt) {
    this.enhancePrompt = enhancePrompt;
  }

  /**
   * Generates a PNG image from the given prompt, with no reference or edit source image.
   *
   * @param prompt detailed visual description of the image to generate
   * @return multi-line result string containing the image URL, model, and prompt used
   * @throws IllegalArgumentException if {@code prompt} is blank
   * @throws RuntimeException if the HTTP call fails or Ollama returns no image data
   */
  public String generateImage(String prompt) {
    return generateImage(prompt, null, null);
  }

  /**
   * Generates a PNG image, optionally conditioned on an existing image.
   *
   * @param prompt for a fresh/reference generation, the visual description; for an edit, the
   *     precise change to make
   * @param referenceImageUrl optional URL to use as visual inspiration for a new image; the prompt
   *     is still enhanced. Mutually exclusive with {@code editImageUrl}.
   * @param editImageUrl optional URL to a previously generated image to precisely modify; the
   *     prompt is used as-is, without enhancement. Mutually exclusive with {@code
   *     referenceImageUrl}.
   * @return multi-line result string containing the image URL, model, and prompt used
   * @throws IllegalArgumentException if {@code prompt} is blank, both source URLs are given, or a
   *     source image can't be fetched
   * @throws RuntimeException if the HTTP call fails or Ollama returns no image data
   */
  public String generateImage(
      final String prompt,
      final @Nullable String referenceImageUrl,
      final @Nullable String editImageUrl) {
    if (prompt == null || prompt.isBlank()) {
      throw new IllegalArgumentException("A non-empty image description is required.");
    }
    if (referenceImageUrl != null && editImageUrl != null) {
      throw new IllegalArgumentException(
          "Provide either reference_image_url or edit_image_url, not both.");
    }

    final boolean isEdit = editImageUrl != null;
    final @Nullable String sourceImageUrl = isEdit ? editImageUrl : referenceImageUrl;
    final String key =
        (sourceImageUrl == null ? "" : (isEdit ? "edit:" : "ref:") + sourceImageUrl + "|")
            + prompt.toLowerCase(Locale.ROOT).strip();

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
      final @Nullable String base64Source =
          sourceImageUrl == null ? null : fetchImageAsBase64(sourceImageUrl);
      // Edit instructions are differential ("make the sky darker") — the enhancer is text-only
      // and has no view of the source image, so running an edit through it risks inventing
      // details that conflict with what should be left alone. Reference-image generation is
      // still a fresh generation, so it gets the same enhancement as a bare prompt.
      final String finalPrompt = isEdit ? prompt : preparePrompt(prompt);
      final String generatedUrl =
          callOllamaAndSavePng(
              buildImageRequestBody(finalPrompt, base64Source), parseTimeoutSeconds());

      final String result =
          "Image generated successfully.\n"
              + "URL:    "
              + generatedUrl
              + "\n"
              + captionLine(generatedUrl)
              + "Model:  "
              + imageModel
              + "\n"
              + "Prompt: "
              + finalPrompt
              + (finalPrompt.equals(prompt) ? "" : "\nOriginal prompt: " + prompt)
              + (sourceImageUrl == null
                  ? ""
                  : "\n" + (isEdit ? "Edited from: " : "Reference: ") + sourceImageUrl);

      future.complete(result);
      inProgressImages.remove(key);
      return result;

    } catch (IOException | InterruptedException e) {
      Thread.currentThread().interrupt();
      RuntimeException ex = new RuntimeException("Image generation failed: " + e.getMessage(), e);
      future.completeExceptionally(ex);
      inProgressImages.remove(key);
      throw ex;
    } catch (RuntimeException e) {
      future.completeExceptionally(e);
      inProgressImages.remove(key);
      throw e;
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

  private ObjectNode buildImageRequestBody(
      final String prompt, final @Nullable String base64Source) {
    final ObjectNode body = mapper.createObjectNode();
    body.put("model", imageModel);
    body.put(PROMPT, prompt);
    body.put("stream", false);
    if (base64Source != null) {
      body.putArray("images").add(base64Source);
    }
    if (imageWidth > 0 || imageHeight > 0) {
      final ObjectNode options = body.putObject("options");
      if (imageWidth > 0) options.put("width", imageWidth);
      if (imageHeight > 0) options.put("height", imageHeight);
    }
    return body;
  }

  // "Caption: …\n" for the saved image, or "" (no captioner, or it gave nothing).
  private String captionLine(final String url) throws IOException {
    if (captioner == null) return "";
    final Path png = imageDir.resolve(url.substring(url.lastIndexOf('/') + 1));
    return captioner.caption(Files.readAllBytes(png)).map(c -> "Caption: " + c + "\n").orElse("");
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

  /**
   * Fetches an image (reference or edit source) from an http(s) URL and returns it base64-encoded
   * for Ollama's {@code images} request field.
   *
   * @param url the image URL — any reachable http(s) URL, not limited to this router's own
   * @return base64-encoded image bytes
   * @throws IllegalArgumentException if the URL is malformed, non-http(s), unreachable, doesn't
   *     return an image, or exceeds {@link #MAX_SOURCE_IMAGE_BYTES}
   */
  private String fetchImageAsBase64(final String url) {
    final URI uri;
    try {
      uri = URI.create(url);
    } catch (IllegalArgumentException e) {
      throw new IllegalArgumentException("Invalid image URL: " + url, e);
    }
    final String scheme = uri.getScheme();
    if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
      throw new IllegalArgumentException("Image URL must be http or https: " + url);
    }
    // Ai-router#10: nothing on this network but the router's own generated images, and no
    // redirect is followed.
    final GuardedFetcher.Got got;
    try {
      got = sources.get(url);
    } catch (GuardedFetcher.Refused e) {
      throw new IllegalArgumentException(
          "Could not fetch image URL: " + url + " (" + UrlGuard.why(e, url) + ")", e);
    }
    if (!got.type().toLowerCase(Locale.ROOT).startsWith("image/")) {
      throw new IllegalArgumentException(
          "URL did not return an image (Content-Type: '" + got.type() + "'): " + url);
    }
    final byte[] bytes = got.body();
    return Base64.getEncoder().encodeToString(bytes);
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

    final HttpResponse<String> httpResponse;
    try (NodeGate.Permit ignored =
        nodeGates.acquire(imageUrl, requestBody.path("model").asText(null), Priority.INTERACTIVE)) {
      httpResponse = client.send(request, HttpResponse.BodyHandlers.ofString());
    }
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

    Files.createDirectories(imageDir);
    final String filename = "generated_" + UUID.randomUUID() + ".png";
    final Path outPath = imageDir.resolve(filename);
    Files.write(outPath, Base64.getDecoder().decode(base64Data));

    final String url = routerBaseUrl.stripTrailing() + "/images/" + filename;
    log.info(
        "GenerateImageTool.generateImage: saved {} bytes → {}", outPath.toFile().length(), url);
    return url;
  }

  /**
   * Enhances a bare image prompt using the Subject-Context-Style framework via the fast model
   * ({@code role=fast}). Thinking is disabled so reasoning can't consume the 256-token budget.
   * Returns the original prompt unchanged on any failure.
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
      body.put("think", false);
      body.putObject("options").put("num_ctx", fastNumCtx).put("num_predict", 256);

      HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
      HttpRequest request =
          HttpRequest.newBuilder()
              .uri(URI.create(fastModelUrl + "/api/chat"))
              .header("Content-Type", "application/json")
              .timeout(Duration.ofSeconds(30))
              .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)))
              .build();

      final HttpResponse<String> response;
      try (NodeGate.Permit ignored =
          nodeGates.acquire(fastModelUrl, fastModelName, Priority.INTERACTIVE)) {
        response = client.send(request, HttpResponse.BodyHandlers.ofString());
      }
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
   * It calls {@link #generateImage(String, String, String)} for the actual generation and wraps the
   * result in the multi-part MCP content format required by the protocol layer.
   *
   * @param prompt for a fresh/reference generation, the visual description; for an edit, the
   *     precise change to make
   * @param referenceImageUrl optional URL to use as visual inspiration for a new image
   * @param editImageUrl optional URL to a previously generated image to precisely modify
   * @return MCP content array: {@code [{type:"text", text:…}, {type:"image", data:…, mimeType:…}]}
   * @throws Exception if generation or file I/O fails
   */
  public ArrayNode generateImageContent(
      final String prompt,
      final @Nullable String referenceImageUrl,
      final @Nullable String editImageUrl)
      throws Exception {
    final String result = generateImage(prompt, referenceImageUrl, editImageUrl);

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
      final Path imagePath = imageDir.resolve(filename);
      if (Files.exists(imagePath)) {
        final String base64 = Base64.getEncoder().encodeToString(Files.readAllBytes(imagePath));
        content.add(
            f.objectNode().put("type", IMAGE).put("data", base64).put("mimeType", "image/png"));
      }
    }
    return content;
  }

  /**
   * Image-request verbs, matched as whole words: "withdraw", "makeup" or "reproduce" must not count
   * ("explain why withdrawing troops..." used to generate an image, "drawing" in "withdrawing"
   * supplying the noun).
   */
  private static final Pattern IMAGE_VERB =
      Pattern.compile(
          "\\b(?:generate|create|draw|make|paint|render|produce)\\b", Pattern.CASE_INSENSITIVE);

  /** Image nouns (singular or plural), matched as whole words. */
  private static final Pattern IMAGE_NOUN =
      Pattern.compile(
          "\\b(?:image|picture|photo|photograph|illustration|artwork|painting|drawing|portrait"
              + "|landscape)s?\\b",
          Pattern.CASE_INSENSITIVE);

  /**
   * Returns {@code true} if the prompt appears to be an image-generation request (requires both an
   * action verb and an image-type noun), or carries the {@link #EDIT_MARKER_PREFIX} the
   * OpenAI-compatible auto-execute path uses to force-route a detected "edit the previous image"
   * follow-up straight to this tool.
   *
   * @param prompt the user prompt to test
   * @return {@code true} if the prompt is an image-generation (or image-edit) request
   */
  public static boolean isImageRequest(final String prompt) {
    if (prompt == null || prompt.isBlank()) return false;
    return prompt.startsWith(EDIT_MARKER_PREFIX)
        || IMAGE_VERB.matcher(prompt).find() && IMAGE_NOUN.matcher(prompt).find();
  }
}
