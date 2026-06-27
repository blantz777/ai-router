package com.lantz.airouter.mealie;

import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/mealie/api")
@ConditionalOnProperty(name = "mealie.enabled", havingValue = "true")
public class RecipeController {

    private final RecipeAnthropicService anthropicService;
    private final MealieService mealieService;

    public RecipeController(
            RecipeAnthropicService anthropicService, MealieService mealieService) {
        this.anthropicService = anthropicService;
        this.mealieService = mealieService;
    }

    @PostMapping("/generate")
    public ResponseEntity<?> generate(@RequestBody Map<String, String> body) {
        String prompt = body.get("prompt");
        if (prompt == null || prompt.isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "prompt is required"));
        }
        try {
            String recipeJson = anthropicService.generateRecipeJson(prompt);
            return ResponseEntity.ok().header("Content-Type", "application/json").body(recipeJson);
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
