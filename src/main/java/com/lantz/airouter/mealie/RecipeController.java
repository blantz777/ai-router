package com.lantz.airouter.mealie;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lantz.airouter.tools.GenerateImageTool;
import java.nio.file.Files;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/mealie/api")
public class RecipeController {

  private final RecipeAnthropicService anthropicService;
  private final MealieService mealieService;
  private final GenerateImageTool generateImageTool;
  private final ObjectMapper objectMapper;

  public RecipeController(
      RecipeAnthropicService anthropicService,
      MealieService mealieService,
      GenerateImageTool generateImageTool,
      ObjectMapper objectMapper) {
    this.anthropicService = anthropicService;
    this.mealieService = mealieService;
    this.generateImageTool = generateImageTool;
    this.objectMapper = objectMapper;
  }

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
