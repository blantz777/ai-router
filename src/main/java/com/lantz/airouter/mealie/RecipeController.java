package com.lantz.airouter.mealie;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lantz.airouter.tools.GenerateImageTool;
import java.nio.file.Files;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/**
 * REST endpoints backing the Mealie recipe-import UI: AI recipe generation from a text prompt or
 * transcribed video/audio (uploaded or downloaded from a link), URL import, illustration
 * generation, and saving to Mealie.
 */
@RestController
@RequestMapping("/mealie/api")
public class RecipeController {

  private static final Logger log = LoggerFactory.getLogger(RecipeController.class);

  static final String GENERATE_FAILED = "We couldn't create that recipe. Please try again.";
  static final String IMPORT_FAILED =
      "Your cookbook couldn't read a recipe from that page. If it's a video post, use the video"
          + " option instead.";
  static final String UPLOAD_FAILED = "We couldn't read that file. Please try a different one.";
  static final String IMAGE_FAILED = "We couldn't make a picture this time. You can try again.";
  static final String SAVE_FAILED = "We couldn't save to your cookbook. Please try again.";

  private final RecipeAnthropicService anthropicService;
  private final MealieService mealieService;
  private final GenerateImageTool generateImageTool;
  private final WhisperService whisperService;
  private final VideoDownloadService videoDownloadService;
  private final RecipeJobService jobService;
  private final VideoFrameService frameService;
  private final ObjectMapper objectMapper;

  /**
   * Creates the controller with all services required to generate, import, illustrate, and save
   * recipes.
   *
   * @param anthropicService generates recipe JSON from a text prompt or transcript
   * @param mealieService imports recipes by URL and saves recipe JSON into Mealie
   * @param generateImageTool generates the recipe illustration image
   * @param whisperService transcribes uploaded recipe video/audio files
   * @param videoDownloadService downloads recipe videos from social-media links
   * @param jobService runs long video imports in the background
   * @param frameService reads on-screen text and visible ingredients from video frames
   * @param objectMapper shared Jackson mapper
   */
  public RecipeController(
      RecipeAnthropicService anthropicService,
      MealieService mealieService,
      GenerateImageTool generateImageTool,
      WhisperService whisperService,
      VideoDownloadService videoDownloadService,
      RecipeJobService jobService,
      VideoFrameService frameService,
      ObjectMapper objectMapper) {
    this.anthropicService = anthropicService;
    this.mealieService = mealieService;
    this.generateImageTool = generateImageTool;
    this.whisperService = whisperService;
    this.videoDownloadService = videoDownloadService;
    this.jobService = jobService;
    this.frameService = frameService;
    this.objectMapper = objectMapper;
  }

  /**
   * Generates a complete recipe as JSON from a free-text description.
   *
   * @param body request body containing a {@code "prompt"} field
   * @return 200 with the generated recipe object, 400 if {@code prompt} is missing/blank, or 500
   *     with an {@code "error"} field if generation fails
   */
  @PostMapping("/generate")
  public ResponseEntity<?> generate(@RequestBody Map<String, String> body) {
    String prompt = body.get("prompt");
    if (prompt == null || prompt.isBlank()) {
      return ResponseEntity.badRequest().body(Map.of("error", "prompt is required"));
    }
    try {
      String recipeJson = anthropicService.generateRecipeJson(prompt);
      Object recipe = objectMapper.readValue(recipeJson, Object.class);
      return ResponseEntity.ok(recipe);
    } catch (Exception e) {
      return failure(e, GENERATE_FAILED);
    }
  }

  /**
   * Imports a recipe into Mealie directly from a URL.
   *
   * @param body request body containing a {@code "url"} field
   * @return 200 with the new recipe's {@code "slug"}, 400 if {@code url} is missing/blank, or 500
   *     with an {@code "error"} field if the import fails
   */
  @PostMapping("/import-url")
  public ResponseEntity<?> importUrl(@RequestBody Map<String, String> body) {
    String url = body.get("url");
    if (url == null || url.isBlank()) {
      return ResponseEntity.badRequest().body(Map.of("error", "url is required"));
    }
    try {
      String slug = mealieService.importFromUrl(url);
      return ResponseEntity.ok(Map.of("slug", slug));
    } catch (Exception e) {
      return failure(e, IMPORT_FAILED);
    }
  }

  /**
   * Starts a background job that transcribes an uploaded video/audio file and generates a recipe
   * from the transcript. Poll {@link #job(String)} for the result.
   *
   * @param file the uploaded recipe video/audio file
   * @return 202 with the {@code "jobId"} to poll, 400 if the file is empty, or 500 with an {@code
   *     "error"} field if the upload cannot be read
   */
  @PostMapping("/transcribe")
  public ResponseEntity<?> transcribe(@RequestParam("file") MultipartFile file) {
    if (file.isEmpty()) {
      return ResponseEntity.badRequest().body(Map.of("error", "file is required"));
    }
    byte[] bytes;
    try {
      // Read now: Spring deletes the multipart temp file once this request returns.
      bytes = file.getBytes();
    } catch (Exception e) {
      return failure(e, UPLOAD_FAILED);
    }
    String filename = file.getOriginalFilename();
    String jobId =
        jobService.submit(
            () -> {
              String transcript = whisperService.transcribe(bytes, filename);
              String onScreen = frameService.describe(bytes, filename);
              if (transcript.isBlank() && onScreen.isBlank()) {
                throw new IllegalStateException("No speech or on-screen text found in the video");
              }
              return recipeFromVideo(new VideoText(transcript, onScreen, "", ""), null);
            });
    return ResponseEntity.accepted().body(Map.of("jobId", jobId));
  }

  /**
   * Starts a background job that downloads the video behind a social-media link (e.g. a Facebook
   * reel), transcribes it, and generates a recipe from the transcript plus the post's caption. Poll
   * {@link #job(String)} for the result.
   *
   * <p>The caption is included because many recipe reels are music-only, with the ingredients and
   * steps written in the post text rather than spoken.
   *
   * @param body request body containing a {@code "url"} field
   * @return 202 with the {@code "jobId"} to poll, or 400 if {@code url} is missing/blank or not an
   *     http(s) link
   */
  @PostMapping("/transcribe-url")
  public ResponseEntity<?> transcribeUrl(@RequestBody Map<String, String> body) {
    String url = body.get("url");
    if (url == null || url.isBlank()) {
      return ResponseEntity.badRequest().body(Map.of("error", "url is required"));
    }
    String link = url.strip();
    try {
      VideoDownloadService.validateUrl(link);
    } catch (IllegalArgumentException e) {
      return ResponseEntity.badRequest().body(FriendlyErrors.body(e, FriendlyErrors.NOT_A_VIDEO));
    }
    String jobId =
        jobService.submit(
            () -> {
              VideoDownloadService.DownloadedMedia media = videoDownloadService.download(link);
              String transcript = whisperService.transcribe(media.bytes(), media.filename());
              String onScreen = frameService.describe(media.bytes(), media.filename());
              if (transcript.isBlank() && onScreen.isBlank() && media.description().isBlank()) {
                throw new IllegalStateException(
                    "No speech, on-screen text, or caption found for this video");
              }
              return recipeFromVideo(
                  new VideoText(transcript, onScreen, media.description(), media.title()), link);
            });
    return ResponseEntity.accepted().body(Map.of("jobId", jobId));
  }

  /**
   * Reports the state of a background video-import job.
   *
   * @param id the job id returned by {@link #transcribe} or {@link #transcribeUrl}
   * @return 200 with {@code {"status": "running"}}, {@code {"status": "done", "recipe": ...}} or
   *     {@code {"status": "error", "error": ...}}; 404 if the job is unknown or expired
   */
  @GetMapping("/jobs/{id}")
  public ResponseEntity<?> job(@PathVariable String id) {
    return jobService
        .get(id)
        .<ResponseEntity<?>>map(
            job ->
                switch (job.status()) {
                  case RUNNING -> ResponseEntity.ok(Map.of("status", "running"));
                  case DONE -> ResponseEntity.ok(Map.of("status", "done", "recipe", job.recipe()));
                  case ERROR ->
                      ResponseEntity.ok(
                          Map.of("status", "error", "error", job.error(), "detail", job.detail()));
                })
        .orElseGet(
            () ->
                ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("error", "Unknown or expired job")));
  }

  /**
   * Everything gathered from a video for the recipe prompt; blank strings mean "not available".
   *
   * @param transcript what Whisper heard
   * @param onScreen the vision model's notes on text overlays and visible ingredients
   * @param caption the post caption (linked videos only)
   * @param title the post title (linked videos only)
   */
  record VideoText(String transcript, String onScreen, String caption, String title) {}

  /**
   * Generates the recipe and, for linked videos, records the link as Mealie's {@code orgURL} so the
   * saved recipe points back to the post (there is no recipe page to link to otherwise).
   */
  @SuppressWarnings("unchecked")
  private Object recipeFromVideo(VideoText text, String sourceUrl) throws Exception {
    String recipeJson = anthropicService.generateRecipeJson(buildVideoPrompt(text));
    Object recipe = objectMapper.readValue(recipeJson, Object.class);
    if (sourceUrl != null && recipe instanceof Map<?, ?> map) {
      ((Map<String, Object>) map).put("orgURL", sourceUrl);
    }
    return recipe;
  }

  static String buildVideoPrompt(VideoText text) {
    StringBuilder prompt =
        new StringBuilder(
            "the recipe in this cooking video. Keep the ingredients and amounts the video gives;"
                + " fill in only what it leaves out.");
    if (!text.onScreen().isBlank()) {
      prompt
          .append("\n\nOn-screen text and visible ingredients, read from video frames in order")
          .append(" (consecutive batches can overlap, so merge duplicates):\n\n")
          .append(text.onScreen());
    }
    if (!text.transcript().isBlank()) {
      prompt
          .append("\n\nSpeech transcript (ignore it if it is song lyrics or not about cooking):")
          .append("\n\n")
          .append(text.transcript());
    }
    if (!text.caption().isBlank()) {
      prompt
          .append("\n\nThe post's caption, which may list the ingredients and steps:\n\n")
          .append(text.caption());
    }
    if (!text.title().isBlank()) {
      // Social-media titles are often just "Video by <author>" or the caption's first line, so
      // offer it as a hint rather than the name.
      prompt
          .append("\n\nThe post's title, a possible hint for the recipe name (ignore it if it is ")
          .append("just an author name or not a dish name): ")
          .append(text.title());
    }
    return prompt.toString();
  }

  /**
   * Generates an illustration for a recipe and uploads it to Mealie as that recipe's image.
   *
   * @param body request body containing {@code "slug"} (required), and optional {@code "name"} and
   *     {@code "description"} used to build the image prompt
   * @return 200 with {@code {"success": true}}, 400 if {@code slug} is missing/blank, or 500 with
   *     an {@code "error"} field if generation or upload fails
   */
  @PostMapping("/image")
  public ResponseEntity<?> generateImage(@RequestBody Map<String, String> body) {
    String slug = body.get("slug");
    String name = body.get("name");
    if (slug == null || slug.isBlank()) {
      return ResponseEntity.badRequest().body(Map.of("error", "slug is required"));
    }
    try {
      String prompt = buildImagePrompt(name, body.get("description"));
      String result = generateImageTool.generateImage(prompt);
      String imageUrl = "";
      for (String line : result.split("\n")) {
        if (line.startsWith("URL:")) {
          imageUrl = line.substring(4).strip();
          break;
        }
      }
      String filename = imageUrl.substring(imageUrl.lastIndexOf('/') + 1);
      byte[] imageBytes = Files.readAllBytes(GenerateImageTool.IMAGE_DIR.resolve(filename));
      mealieService.uploadRecipeImage(slug, imageBytes);
      return ResponseEntity.ok(Map.of("success", true));
    } catch (Exception e) {
      return failure(e, IMAGE_FAILED);
    }
  }

  /** Logs the technical failure and returns a 500 carrying a plain-language message. */
  private static ResponseEntity<?> failure(Exception e, String fallback) {
    log.warn("Mealie request failed: {}", FriendlyErrors.detail(e));
    return ResponseEntity.internalServerError().body(FriendlyErrors.body(e, fallback));
  }

  static String buildImagePrompt(String name, String description) {
    String base = (name != null && !name.isBlank()) ? name : "the recipe";
    String detail = (description != null && !description.isBlank()) ? ". " + description : "";
    return "Stylized food illustration of "
        + base
        + detail
        + ". Colorful flat design cookbook art, warm inviting colors, "
        + "illustrated style, NOT photographic, NOT realistic photo.";
  }

  /**
   * Saves recipe JSON (as generated by {@link #generate} or {@link #transcribe}) into Mealie.
   *
   * @param recipeJson the full recipe as a raw JSON string
   * @return 200 with the saved recipe's {@code "slug"} and final {@code "name"} (e.g. {@code "Pasta
   *     (2)"} when the name was taken), or 500 with an {@code "error"} field if saving fails
   */
  @PostMapping("/save")
  public ResponseEntity<?> save(@RequestBody String recipeJson) {
    try {
      MealieService.SavedRecipe saved = mealieService.saveRecipe(recipeJson);
      return ResponseEntity.ok(Map.of("slug", saved.slug(), "name", saved.name()));
    } catch (Exception e) {
      return failure(e, SAVE_FAILED);
    }
  }
}
