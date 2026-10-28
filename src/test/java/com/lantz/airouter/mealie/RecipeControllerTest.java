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
import org.springframework.web.multipart.MultipartFile;

@ExtendWith(MockitoExtension.class)
@DisplayName("RecipeController")
class RecipeControllerTest {

  @Mock private RecipeAnthropicService anthropicService;
  @Mock private MealieService mealieService;
  @Mock private GenerateImageTool generateImageTool;
  @Mock private WhisperService whisperService;
  @Mock private VideoDownloadService videoDownloadService;
  @Mock private VideoFrameService frameService;

  private RecipeController controller;

  @BeforeEach
  void setUp() {
    controller =
        new RecipeController(
            anthropicService,
            mealieService,
            generateImageTool,
            whisperService,
            videoDownloadService,
            new RecipeJobService(new DirectExecutorService(), java.time.Clock.systemUTC()),
            frameService,
            new ObjectMapper());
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
  @DisplayName("save success returns 200 with slug and the name it was saved under")
  void saveSuccess() throws Exception {
    when(mealieService.saveRecipe("{\"name\":\"Pasta\"}"))
        .thenReturn(new MealieService.SavedRecipe("pasta-2", "Pasta (2)"));
    ResponseEntity<?> response = controller.save("{\"name\":\"Pasta\"}");
    assertEquals(HttpStatus.OK, response.getStatusCode());
    @SuppressWarnings("unchecked")
    Map<String, String> body = (Map<String, String>) response.getBody();
    assertEquals("pasta-2", body.get("slug"));
    assertEquals("Pasta (2)", body.get("name"));
  }

  @Test
  @DisplayName("save with exception returns 500")
  void saveException() throws Exception {
    when(mealieService.saveRecipe(anyString())).thenThrow(new RuntimeException("save failed"));
    ResponseEntity<?> response = controller.save("{\"name\":\"Pasta\"}");
    assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, response.getStatusCode());
  }

  /** Submits via the controller, then reads the finished job back through the jobs endpoint. */
  @SuppressWarnings("unchecked")
  private Map<String, Object> jobResult(ResponseEntity<?> submitted) {
    assertEquals(HttpStatus.ACCEPTED, submitted.getStatusCode());
    String jobId = (String) ((Map<String, Object>) submitted.getBody()).get("jobId");
    ResponseEntity<?> polled = controller.job(jobId);
    assertEquals(HttpStatus.OK, polled.getStatusCode());
    return (Map<String, Object>) polled.getBody();
  }

  @Test
  @DisplayName("transcribe with empty file returns 400")
  void transcribeEmptyFile() {
    MockMultipartFile file = new MockMultipartFile("file", "video.mp4", "video/mp4", new byte[0]);
    ResponseEntity<?> response = controller.transcribe(file);
    assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
  }

  @Test
  @DisplayName("transcribe with unreadable upload returns 500")
  void transcribeUnreadableFile() throws Exception {
    MultipartFile file = mock(MultipartFile.class);
    when(file.isEmpty()).thenReturn(false);
    when(file.getBytes()).thenThrow(new java.io.IOException("disk gone"));
    ResponseEntity<?> response = controller.transcribe(file);
    assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, response.getStatusCode());
  }

  @Test
  @DisplayName("transcribe job with no speech and no on-screen text ends in error")
  void transcribeNothingFound() throws Exception {
    MockMultipartFile file =
        new MockMultipartFile("file", "video.mp4", "video/mp4", new byte[] {1, 2, 3});
    when(whisperService.transcribe(any(), anyString())).thenReturn("   ");
    when(frameService.describe(any(), anyString())).thenReturn("");
    Map<String, Object> job = jobResult(controller.transcribe(file));
    assertEquals("error", job.get("status"));
    assertEquals(FriendlyErrors.NO_RECIPE, job.get("error"));
    verifyNoInteractions(anthropicService);
  }

  @Test
  @DisplayName("transcribe job success sends transcript and on-screen text, adds no orgURL")
  void transcribeSuccess() throws Exception {
    MockMultipartFile file =
        new MockMultipartFile("file", "video.mp4", "video/mp4", new byte[] {1, 2, 3});
    when(whisperService.transcribe(any(), eq("video.mp4"))).thenReturn("mix flour and water");
    when(frameService.describe(any(), eq("video.mp4"))).thenReturn("2 cups flour");
    when(anthropicService.generateRecipeJson(anyString())).thenReturn("{\"name\":\"Bread\"}");
    Map<String, Object> job = jobResult(controller.transcribe(file));
    assertEquals("done", job.get("status"));
    assertEquals(Map.of("name", "Bread"), job.get("recipe"));
    verify(anthropicService)
        .generateRecipeJson(
            RecipeController.buildVideoPrompt(
                new RecipeController.VideoText("mix flour and water", "2 cups flour", "", "")));
  }

  @Test
  @DisplayName("transcribe job with music-only video still uses on-screen text")
  void transcribeOnScreenOnly() throws Exception {
    MockMultipartFile file =
        new MockMultipartFile("file", "video.mp4", "video/mp4", new byte[] {1, 2, 3});
    when(whisperService.transcribe(any(), anyString())).thenReturn("");
    when(frameService.describe(any(), anyString())).thenReturn("half an onion");
    when(anthropicService.generateRecipeJson(anyString())).thenReturn("{\"name\":\"Soup\"}");
    assertEquals("done", jobResult(controller.transcribe(file)).get("status"));
  }

  @Test
  @DisplayName("transcribe job with whisper exception ends in error")
  void transcribeWhisperException() throws Exception {
    MockMultipartFile file =
        new MockMultipartFile("file", "video.mp4", "video/mp4", new byte[] {1, 2, 3});
    when(whisperService.transcribe(any(), anyString()))
        .thenThrow(new RuntimeException("Whisper down"));
    Map<String, Object> job = jobResult(controller.transcribe(file));
    assertEquals("error", job.get("status"));
    assertEquals(RecipeJobService.FALLBACK_ERROR, job.get("error"));
    assertEquals("Whisper down", job.get("detail"));
  }

  private static VideoDownloadService.DownloadedMedia media(String caption) {
    return new VideoDownloadService.DownloadedMedia(
        new byte[] {1, 2, 3}, "media.mp4", "Reel", caption);
  }

  @Test
  @DisplayName("transcribeUrl with null url returns 400")
  void transcribeUrlNullUrl() {
    assertEquals(HttpStatus.BAD_REQUEST, controller.transcribeUrl(Map.of()).getStatusCode());
  }

  @Test
  @DisplayName("transcribeUrl with blank url returns 400")
  void transcribeUrlBlankUrl() {
    assertEquals(
        HttpStatus.BAD_REQUEST, controller.transcribeUrl(Map.of("url", " ")).getStatusCode());
  }

  @Test
  @DisplayName("transcribeUrl with a non-http url returns 400 without starting a job")
  void transcribeUrlInvalidUrl() throws Exception {
    assertEquals(
        HttpStatus.BAD_REQUEST, controller.transcribeUrl(Map.of("url", "ftp://x")).getStatusCode());
    verifyNoInteractions(videoDownloadService);
  }

  @Test
  @DisplayName("transcribeUrl job sends everything to the model and records the source link")
  void transcribeUrlSuccess() throws Exception {
    when(videoDownloadService.download("https://fb.com/reel/1")).thenReturn(media("2 eggs"));
    when(whisperService.transcribe(any(), eq("media.mp4"))).thenReturn("whisk the eggs");
    when(frameService.describe(any(), eq("media.mp4"))).thenReturn("fry 2 minutes");
    when(anthropicService.generateRecipeJson(anyString())).thenReturn("{\"name\":\"Omelette\"}");

    Map<String, Object> job =
        jobResult(controller.transcribeUrl(Map.of("url", " https://fb.com/reel/1 ")));

    assertEquals("done", job.get("status"));
    assertEquals(Map.of("name", "Omelette", "orgURL", "https://fb.com/reel/1"), job.get("recipe"));
    verify(anthropicService)
        .generateRecipeJson(
            RecipeController.buildVideoPrompt(
                new RecipeController.VideoText(
                    "whisk the eggs", "fry 2 minutes", "2 eggs", "Reel")));
  }

  @Test
  @DisplayName("transcribeUrl job with only a caption still generates")
  void transcribeUrlCaptionOnly() throws Exception {
    when(videoDownloadService.download(anyString())).thenReturn(media("2 eggs, whisk, fry"));
    when(whisperService.transcribe(any(), anyString())).thenReturn("");
    when(frameService.describe(any(), anyString())).thenReturn("");
    when(anthropicService.generateRecipeJson(anyString())).thenReturn("{\"name\":\"Omelette\"}");

    Map<String, Object> job =
        jobResult(controller.transcribeUrl(Map.of("url", "https://fb.com/reel/1")));

    assertEquals("done", job.get("status"));
  }

  @Test
  @DisplayName("transcribeUrl job with only on-screen text still generates")
  void transcribeUrlOnScreenOnly() throws Exception {
    when(videoDownloadService.download(anyString())).thenReturn(media(""));
    when(whisperService.transcribe(any(), anyString())).thenReturn("");
    when(frameService.describe(any(), anyString())).thenReturn("half an onion");
    when(anthropicService.generateRecipeJson(anyString())).thenReturn("{\"name\":\"Soup\"}");

    Map<String, Object> job =
        jobResult(controller.transcribeUrl(Map.of("url", "https://fb.com/reel/1")));

    assertEquals("done", job.get("status"));
  }

  @Test
  @DisplayName("transcribeUrl job with non-object model output adds no orgURL")
  void transcribeUrlNonObject() throws Exception {
    when(videoDownloadService.download(anyString())).thenReturn(media("1 egg"));
    when(whisperService.transcribe(any(), anyString())).thenReturn("");
    when(frameService.describe(any(), anyString())).thenReturn("");
    when(anthropicService.generateRecipeJson(anyString())).thenReturn("[\"not a recipe\"]");

    Map<String, Object> job =
        jobResult(controller.transcribeUrl(Map.of("url", "https://fb.com/reel/1")));

    assertEquals(java.util.List.of("not a recipe"), job.get("recipe"));
  }

  @Test
  @DisplayName("transcribeUrl job with nothing to use ends in error")
  void transcribeUrlNothingToUse() throws Exception {
    when(videoDownloadService.download(anyString())).thenReturn(media(""));
    when(whisperService.transcribe(any(), anyString())).thenReturn("  ");
    when(frameService.describe(any(), anyString())).thenReturn("");

    Map<String, Object> job =
        jobResult(controller.transcribeUrl(Map.of("url", "https://fb.com/reel/1")));

    assertEquals("error", job.get("status"));
    verifyNoInteractions(anthropicService);
  }

  @Test
  @DisplayName("transcribeUrl job with download failure ends in error")
  void transcribeUrlDownloadFailure() throws Exception {
    when(videoDownloadService.download(anyString()))
        .thenThrow(new RuntimeException("yt-dlp failed"));

    Map<String, Object> job =
        jobResult(controller.transcribeUrl(Map.of("url", "https://fb.com/reel/1")));

    assertEquals("error", job.get("status"));
    assertEquals(FriendlyErrors.PRIVATE_POST, job.get("error"));
    assertEquals("yt-dlp failed", job.get("detail"));
  }

  @Test
  @DisplayName("buildVideoPrompt includes each available section and skips blank ones")
  void buildVideoPromptSections() {
    String all =
        RecipeController.buildVideoPrompt(
            new RecipeController.VideoText("spoken", "overlay", "caption", "Title"));
    assertTrue(all.startsWith("the recipe in this cooking video. Keep the ingredients"));
    assertTrue(all.contains("read from video frames in order"));
    assertTrue(all.contains("overlay"));
    assertTrue(all.contains("Speech transcript (ignore it if it is song lyrics"));
    assertTrue(all.contains("spoken"));
    assertTrue(
        all.contains("The post's caption, which may list the ingredients and steps:\n\ncaption"));
    assertTrue(all.endsWith("not a dish name): Title"));
    assertTrue(all.indexOf("overlay") < all.indexOf("spoken"));

    String none = RecipeController.buildVideoPrompt(new RecipeController.VideoText("", "", "", ""));
    assertEquals(
        "the recipe in this cooking video. Keep the ingredients and amounts the video gives;"
            + " fill in only what it leaves out.",
        none);
  }

  @Test
  @DisplayName("job reports running while work is in progress")
  void jobRunning() {
    RecipeJobService held =
        new RecipeJobService(
            new DirectExecutorService() {
              @Override
              public void execute(Runnable command) {
                // never run: job stays RUNNING
              }
            },
            java.time.Clock.systemUTC());
    RecipeController c =
        new RecipeController(
            anthropicService,
            mealieService,
            generateImageTool,
            whisperService,
            videoDownloadService,
            held,
            frameService,
            new ObjectMapper());
    String id = held.submit(() -> "x");
    assertEquals(Map.of("status", "running"), c.job(id).getBody());
  }

  @Test
  @DisplayName("job with unknown id returns 404")
  void jobUnknown() {
    assertEquals(HttpStatus.NOT_FOUND, controller.job("nope").getStatusCode());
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
