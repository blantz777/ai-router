package com.lantz.airouter.mealie;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lantz.airouter.tools.GenerateImageTool;
import java.nio.file.Files;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/**
 * REST endpoints backing the Mealie recipe-import UI: AI recipe generation from a text prompt or
 * transcribed video/audio, URL import, illustration generation, and saving to Mealie.
 */
@RestController
@RequestMapping("/mealie/api")
public class RecipeController {

  private final RecipeAnthropicService anthropicService;
  private final MealieService mealieService;
  private final GenerateImageTool generateImageTool;
  private final WhisperService whisperService;
  private final ObjectMapper objectMapper;

  /**
   * Creates the controller with all services required to generate, import, illustrate, and save
   * recipes.
   *
   * @param anthropicService generates recipe JSON from a text prompt or transcript
   * @param mealieService imports recipes by URL and saves recipe JSON into Mealie
   * @param generateImageTool generates the recipe illustration image
   * @param whisperService transcribes uploaded recipe video/audio files
   * @param objectMapper shared Jackson mapper
   */
  public RecipeController(
      RecipeAnthropicService anthropicService,
      MealieService mealieService,
      GenerateImageTool generateImageTool,
      WhisperService whisperService,
      ObjectMapper objectMapper) {
    this.anthropicService = anthropicService;
    this.mealieService = mealieService;
    this.generateImageTool = generateImageTool;
    this.whisperService = whisperService;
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
      return ResponseEntity.internalServerError().body(Map.of("error", e.getMessage()));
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
      return ResponseEntity.internalServerError().body(Map.of("error", e.getMessage()));
    }
  }

  /**
   * Transcribes an uploaded video/audio file and generates a recipe from the transcript.
   *
   * @param file the uploaded recipe video/audio file
   * @return 200 with the generated recipe object, 400 if the file is empty, or 500 with an {@code
   *     "error"} field if transcription or generation fails
   */
  @PostMapping("/transcribe")
  public ResponseEntity<?> transcribe(@RequestParam("file") MultipartFile file) {
    if (file.isEmpty()) {
      return ResponseEntity.badRequest().body(Map.of("error", "file is required"));
    }
    try {
      String transcript = whisperService.transcribe(file.getBytes(), file.getOriginalFilename());
      if (transcript.isBlank()) {
        return ResponseEntity.internalServerError()
            .body(Map.of("error", "Transcription produced no text"));
      }
      String recipeJson =
          anthropicService.generateRecipeJson(
              "the recipe described in this video transcript:\n\n" + transcript);
      Object recipe = objectMapper.readValue(recipeJson, Object.class);
      return ResponseEntity.ok(recipe);
    } catch (Exception e) {
      return ResponseEntity.internalServerError().body(Map.of("error", e.getMessage()));
    }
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
      return ResponseEntity.internalServerError().body(Map.of("error", e.getMessage()));
    }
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
   * @return 200 with the saved recipe's {@code "slug"}, or 500 with an {@code "error"} field if
   *     saving fails
   */
  @PostMapping("/save")
  public ResponseEntity<?> save(@RequestBody String recipeJson) {
    try {
      String slug = mealieService.saveRecipe(recipeJson);
      return ResponseEntity.ok(Map.of("slug", slug));
    } catch (Exception e) {
      return ResponseEntity.internalServerError().body(Map.of("error", e.getMessage()));
    }
  }
}
