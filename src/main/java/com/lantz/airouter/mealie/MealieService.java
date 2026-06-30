package com.lantz.airouter.mealie;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpClient.Version;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

@Service
@ConditionalOnProperty(name = "mealie.enabled", havingValue = "true")
public class MealieService {

  private static final Logger log = LoggerFactory.getLogger(MealieService.class);

  private final HttpClient http;
  private final MealieProperties props;
  private final ObjectMapper objectMapper;

  public MealieService(MealieProperties props, ObjectMapper objectMapper) {
    this.props = props;
    this.objectMapper = objectMapper;
    this.http =
        HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .version(Version.HTTP_1_1)
            .build();
  }

  public String importFromUrl(String url) throws Exception {
    String body = objectMapper.writeValueAsString(Map.of("url", url));
    HttpRequest request =
        HttpRequest.newBuilder()
            .uri(URI.create(props.getBaseUrl() + "/api/recipes/create-from-url"))
            .header("Authorization", "Bearer " + props.getToken())
            .header("Content-Type", "application/json")
            .timeout(Duration.ofSeconds(30))
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build();

    HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
    if (response.statusCode() >= 300) {
      throw new RuntimeException(
          "Mealie API error (" + response.statusCode() + "): " + response.body());
    }
    return response.body().replaceAll("\"", "").trim();
  }

  @SuppressWarnings("unchecked")
  public String saveRecipe(String recipeJson) throws Exception {
    Map<String, Object> recipeMap = objectMapper.readValue(recipeJson, Map.class);
    String name = (String) recipeMap.get("name");
    if (name == null || name.isBlank()) {
      throw new IllegalArgumentException("Recipe must have a name");
    }

    // Create a stub entry to obtain the Mealie-assigned slug
    String createBody = objectMapper.writeValueAsString(Map.of("name", name));
    log.info(
        "MealieService.saveRecipe: POST {} body={}",
        props.getBaseUrl() + "/api/recipes",
        createBody);
    HttpRequest createRequest =
        HttpRequest.newBuilder()
            .uri(URI.create(props.getBaseUrl() + "/api/recipes"))
            .header("Authorization", "Bearer " + props.getToken())
            .header("Content-Type", "application/json")
            .timeout(Duration.ofSeconds(30))
            .POST(HttpRequest.BodyPublishers.ofString(createBody))
            .build();

    HttpResponse<String> createResponse =
        http.send(createRequest, HttpResponse.BodyHandlers.ofString());
    log.info(
        "MealieService.saveRecipe: create response status={} body={}",
        createResponse.statusCode(),
        createResponse.body());
    if (createResponse.statusCode() >= 300) {
      throw new RuntimeException(
          "Mealie API error (" + createResponse.statusCode() + "): " + createResponse.body());
    }
    // Mealie returns the slug as a quoted JSON string
    String slug = createResponse.body().replaceAll("\"", "").trim();

    // PATCH the stub with recipe data. Strip name/slug from the body — the stub already
    // has the correct name from the POST, and including name triggers Mealie's uniqueness
    // check against other recipes even though this is an update, not a rename.
    String patchBody = buildPatchBody(recipeJson);

    HttpRequest patchRequest =
        HttpRequest.newBuilder()
            .uri(URI.create(props.getBaseUrl() + "/api/recipes/" + slug))
            .header("Authorization", "Bearer " + props.getToken())
            .header("Content-Type", "application/json")
            .timeout(Duration.ofSeconds(30))
            .method("PATCH", HttpRequest.BodyPublishers.ofString(patchBody))
            .build();

    HttpResponse<String> patchResponse =
        http.send(patchRequest, HttpResponse.BodyHandlers.ofString());
    if (patchResponse.statusCode() >= 300) {
      deleteStub(slug);
      throw new RuntimeException(
          "Mealie PATCH error (" + patchResponse.statusCode() + "): " + patchResponse.body());
    }

    return slug;
  }

  @SuppressWarnings("unchecked")
  String buildPatchBody(String recipeJson) throws Exception {
    Map<String, Object> recipe = objectMapper.readValue(recipeJson, Map.class);
    // Strip name/slug — the stub already has the correct values and including them
    // triggers Mealie's uniqueness check even during an update.
    recipe.remove("name");
    recipe.remove("slug");
    Object steps = recipe.get("recipeInstructions");
    if (steps instanceof List<?> list) {
      for (Object step : list) {
        if (step instanceof Map<?, ?> stepMap) {
          ((Map<String, Object>) stepMap).put("id", UUID.randomUUID().toString());
        }
      }
    }
    return objectMapper.writeValueAsString(recipe);
  }

  static String toSlug(String name) {
    return name.toLowerCase().replaceAll("[^a-z0-9]+", "-").replaceAll("^-|-$", "");
  }

  private void deleteStub(String slug) {
    try {
      HttpRequest deleteRequest =
          HttpRequest.newBuilder()
              .uri(URI.create(props.getBaseUrl() + "/api/recipes/" + slug))
              .header("Authorization", "Bearer " + props.getToken())
              .timeout(Duration.ofSeconds(10))
              .DELETE()
              .build();
      http.send(deleteRequest, HttpResponse.BodyHandlers.discarding());
    } catch (Exception e) {
      log.warn("MealieService.deleteStub: failed to delete stub slug={}: {}", slug, e.getMessage());
    }
  }
}
