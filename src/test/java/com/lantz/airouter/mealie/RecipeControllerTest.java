package com.lantz.airouter.mealie;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

@ExtendWith(MockitoExtension.class)
@DisplayName("RecipeController")
class RecipeControllerTest {

  @Mock private RecipeAnthropicService anthropicService;
  @Mock private MealieService mealieService;

  private RecipeController controller;

  @BeforeEach
  void setUp() {
    controller = new RecipeController(anthropicService, mealieService, new ObjectMapper());
  }

  @Test
  @DisplayName("generate with null prompt returns 400")
  void generateNullPrompt() {
    ResponseEntity<?> response = controller.generate(Map.of());
    assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
  }

  @Test
  @DisplayName("generate with blank prompt returns 400")
  void generateBlankPrompt() {
    ResponseEntity<?> response = controller.generate(Map.of("prompt", "   "));
    assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
  }

  @Test
  @DisplayName("generate success returns 200 with deserialized recipe object")
  void generateSuccess() throws Exception {
    when(anthropicService.generateRecipeJson("make pasta")).thenReturn("{\"name\":\"Pasta\"}");
    ResponseEntity<?> response = controller.generate(Map.of("prompt", "make pasta"));
    assertEquals(HttpStatus.OK, response.getStatusCode());
    @SuppressWarnings("unchecked")
    Map<String, Object> body = (Map<String, Object>) response.getBody();
    assertEquals("Pasta", body.get("name"));
  }

  @Test
  @DisplayName("generate with exception returns 500")
  void generateException() throws Exception {
    when(anthropicService.generateRecipeJson(anyString()))
        .thenThrow(new RuntimeException("Anthropic down"));
    ResponseEntity<?> response = controller.generate(Map.of("prompt", "make pasta"));
    assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, response.getStatusCode());
  }

  @Test
  @DisplayName("importUrl with null url returns 400")
  void importUrlNullUrl() {
    ResponseEntity<?> response = controller.importUrl(Map.of());
    assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
  }

  @Test
  @DisplayName("importUrl with blank url returns 400")
  void importUrlBlankUrl() {
    ResponseEntity<?> response = controller.importUrl(Map.of("url", ""));
    assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
  }

  @Test
  @DisplayName("importUrl success returns 200 with slug")
  void importUrlSuccess() throws Exception {
    when(mealieService.importFromUrl("https://example.com/recipe")).thenReturn("my-pasta");
    ResponseEntity<?> response = controller.importUrl(Map.of("url", "https://example.com/recipe"));
    assertEquals(HttpStatus.OK, response.getStatusCode());
    @SuppressWarnings("unchecked")
    Map<String, String> body = (Map<String, String>) response.getBody();
    assertEquals("my-pasta", body.get("slug"));
  }

  @Test
  @DisplayName("importUrl with exception returns 500")
  void importUrlException() throws Exception {
    when(mealieService.importFromUrl(anyString())).thenThrow(new RuntimeException("Mealie down"));
    ResponseEntity<?> response = controller.importUrl(Map.of("url", "https://example.com/r"));
    assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, response.getStatusCode());
  }

  @Test
  @DisplayName("save success returns 200 with slug")
  void saveSuccess() throws Exception {
    when(mealieService.saveRecipe("{\"name\":\"Pasta\"}")).thenReturn("pasta");
    ResponseEntity<?> response = controller.save("{\"name\":\"Pasta\"}");
    assertEquals(HttpStatus.OK, response.getStatusCode());
    @SuppressWarnings("unchecked")
    Map<String, String> body = (Map<String, String>) response.getBody();
    assertEquals("pasta", body.get("slug"));
  }

  @Test
  @DisplayName("save with exception returns 500")
  void saveException() throws Exception {
    when(mealieService.saveRecipe(anyString())).thenThrow(new RuntimeException("save failed"));
    ResponseEntity<?> response = controller.save("{\"name\":\"Pasta\"}");
    assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, response.getStatusCode());
  }
}
