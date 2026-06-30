package com.lantz.airouter.mealie;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lantz.airouter.tools.GenerateImageTool;
import java.nio.file.Files;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockMultipartFile;

@ExtendWith(MockitoExtension.class)
@DisplayName("RecipeController")
class RecipeControllerTest {

  @Mock private RecipeAnthropicService anthropicService;
  @Mock private MealieService mealieService;
  @Mock private GenerateImageTool generateImageTool;
  @Mock private WhisperService whisperService;

  private RecipeController controller;

  @BeforeEach
  void setUp() {
    controller =
        new RecipeController(
            anthropicService, mealieService, generateImageTool, whisperService, new ObjectMapper());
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

  @Test
  @DisplayName("transcribe with empty file returns 400")
  void transcribeEmptyFile() {
    MockMultipartFile file = new MockMultipartFile("file", "video.mp4", "video/mp4", new byte[0]);
    ResponseEntity<?> response = controller.transcribe(file);
    assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
  }

  @Test
  @DisplayName("transcribe with blank transcript returns 500")
  void transcribeBlankTranscript() throws Exception {
    MockMultipartFile file =
        new MockMultipartFile("file", "video.mp4", "video/mp4", new byte[] {1, 2, 3});
    when(whisperService.transcribe(any(), anyString())).thenReturn("   ");
    ResponseEntity<?> response = controller.transcribe(file);
    assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, response.getStatusCode());
  }

  @Test
  @DisplayName("transcribe success returns 200 with deserialized recipe object")
  void transcribeSuccess() throws Exception {
    MockMultipartFile file =
        new MockMultipartFile("file", "video.mp4", "video/mp4", new byte[] {1, 2, 3});
    when(whisperService.transcribe(any(), anyString())).thenReturn("mix flour and water");
    when(anthropicService.generateRecipeJson(anyString())).thenReturn("{\"name\":\"Bread\"}");
    ResponseEntity<?> response = controller.transcribe(file);
    assertEquals(HttpStatus.OK, response.getStatusCode());
    @SuppressWarnings("unchecked")
    Map<String, Object> body = (Map<String, Object>) response.getBody();
    assertEquals("Bread", body.get("name"));
  }

  @Test
  @DisplayName("transcribe with whisper exception returns 500")
  void transcribeWhisperException() throws Exception {
    MockMultipartFile file =
        new MockMultipartFile("file", "video.mp4", "video/mp4", new byte[] {1, 2, 3});
    when(whisperService.transcribe(any(), anyString()))
        .thenThrow(new RuntimeException("Whisper down"));
    ResponseEntity<?> response = controller.transcribe(file);
    assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, response.getStatusCode());
  }

  @Test
  @DisplayName("generateImage with null slug returns 400")
  void generateImageNullSlug() {
    ResponseEntity<?> response = controller.generateImage(Map.of());
    assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
  }

  @Test
  @DisplayName("generateImage with blank slug returns 400")
  void generateImageBlankSlug() {
    ResponseEntity<?> response = controller.generateImage(Map.of("slug", ""));
    assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
  }

  @Test
  @DisplayName("generateImage exception returns 500")
  void generateImageException() throws Exception {
    when(generateImageTool.generateImage(anyString())).thenThrow(new RuntimeException("Flux down"));
    ResponseEntity<?> response =
        controller.generateImage(Map.of("slug", "pasta", "name", "Pasta", "description", "Yum"));
    assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, response.getStatusCode());
  }

  @Test
  @DisplayName("buildImagePrompt includes name and description")
  void buildImagePromptWithDescription() {
    String prompt = RecipeController.buildImagePrompt("Pasta", "A creamy dish");
    assertTrue(prompt.contains("Pasta"));
    assertTrue(prompt.contains("A creamy dish"));
    assertTrue(prompt.contains("NOT photographic"));
  }

  @Test
  @DisplayName("buildImagePrompt falls back to 'the recipe' when name is null")
  void buildImagePromptNullName() {
    String prompt = RecipeController.buildImagePrompt(null, null);
    assertTrue(prompt.contains("the recipe"));
  }

  @Test
  @DisplayName("buildImagePrompt falls back to 'the recipe' when name is blank")
  void buildImagePromptBlankName() {
    String prompt = RecipeController.buildImagePrompt("  ", null);
    assertTrue(prompt.contains("the recipe"));
  }

  @Test
  @DisplayName("buildImagePrompt omits description detail when description is blank")
  void buildImagePromptBlankDescription() {
    String withDesc = RecipeController.buildImagePrompt("Pasta", "cheesy");
    String noDesc = RecipeController.buildImagePrompt("Pasta", "");
    assertTrue(withDesc.contains("cheesy"));
    assertFalse(noDesc.contains("cheesy"));
  }

  @Test
  @DisplayName("generateImage returns 500 when result has no URL line")
  void generateImageNoUrlLine() throws Exception {
    when(generateImageTool.generateImage(anyString())).thenReturn("no url here\nanother line");
    ResponseEntity<?> response = controller.generateImage(Map.of("slug", "pasta", "name", "Pasta"));
    assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, response.getStatusCode());
  }

  @Test
  @DisplayName("generateImage success uploads image and returns 200")
  void generateImageSuccess() throws Exception {
    Files.createDirectories(GenerateImageTool.IMAGE_DIR);
    java.nio.file.Path fakeImage = GenerateImageTool.IMAGE_DIR.resolve("test-recipe.png");
    Files.write(fakeImage, new byte[] {1, 2, 3});
    try {
      when(generateImageTool.generateImage(anyString()))
          .thenReturn("URL:http://10.0.1.251:8080/images/test-recipe.png\nsome other line");
      ResponseEntity<?> response =
          controller.generateImage(Map.of("slug", "pasta", "name", "Pasta", "description", "Yum"));
      assertEquals(HttpStatus.OK, response.getStatusCode());
    } finally {
      Files.deleteIfExists(fakeImage);
    }
  }
}
