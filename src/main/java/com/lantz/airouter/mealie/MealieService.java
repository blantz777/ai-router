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

    // Rewrite recipeInstructions ids to valid UUIDs and pin the slug so Mealie
    // doesn't treat this as a rename that collides with another recipe.
    String putBody = assignStepUuids(recipeJson, slug);

    // Update with the full recipe data
    HttpRequest putRequest =
        HttpRequest.newBuilder()
            .uri(URI.create(props.getBaseUrl() + "/api/recipes/" + slug))
            .header("Authorization", "Bearer " + props.getToken())
            .header("Content-Type", "application/json")
            .timeout(Duration.ofSeconds(30))
            .method("PUT", HttpRequest.BodyPublishers.ofString(putBody))
            .build();

    HttpResponse<String> putResponse = http.send(putRequest, HttpResponse.BodyHandlers.ofString());
    if (putResponse.statusCode() >= 300) {
      deleteStub(slug);
      if (putResponse.body().contains("already exists")) {
        // A recipe with this name already exists — overwrite it at its canonical slug.
        String existingSlug = toSlug(name);
        String overwriteBody = assignStepUuids(recipeJson, existingSlug);
        HttpRequest overwriteRequest =
            HttpRequest.newBuilder()
                .uri(URI.create(props.getBaseUrl() + "/api/recipes/" + existingSlug))
                .header("Authorization", "Bearer " + props.getToken())
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(30))
                .method("PUT", HttpRequest.BodyPublishers.ofString(overwriteBody))
                .build();
        HttpResponse<String> overwriteResponse =
            http.send(overwriteRequest, HttpResponse.BodyHandlers.ofString());
        if (overwriteResponse.statusCode() >= 300) {
          throw new RuntimeException(
              "Mealie PUT error ("
                  + overwriteResponse.statusCode()
                  + "): "
                  + overwriteResponse.body());
        }
        return existingSlug;
      }
      throw new RuntimeException(
          "Mealie PUT error (" + putResponse.statusCode() + "): " + putResponse.body());
    }

    return slug;
  }

  @SuppressWarnings("unchecked")
  private String assignStepUuids(String recipeJson, String slug) throws Exception {
    Map<String, Object> recipe = objectMapper.readValue(recipeJson, Map.class);
    recipe.put("slug", slug);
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
