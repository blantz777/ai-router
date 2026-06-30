package com.lantz.airouter.mealie;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpClient.Version;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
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

    // Delete any existing recipes with this name so the PATCH won't collide.
    deleteExistingByName(name);

    // Create a stub entry to obtain the Mealie-assigned slug
    String createBody = objectMapper.writeValueAsString(Map.of("name", name));
    log.info("MealieService.saveRecipe: POST /api/recipes body={}", createBody);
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

    // Fetch the stub's UUID — Mealie's uniqueness check exempts the current recipe only
    // when the request body includes the recipe's own `id`. Without it, Mealie sees the
    // stored name, finds this recipe itself, and returns 400 "already exists".
    String recipeId = fetchRecipeId(slug);

    // PATCH the stub with full recipe data. We include `id` so Mealie's uniqueness check
    // can exclude this recipe from the name-conflict scan. We omit `name`/`slug` because
    // the stub already has the correct values set by the POST.
    String patchBody = buildPatchBody(recipeJson, recipeId);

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

  /** Search Mealie for recipes whose name matches exactly and delete all of them. */
  @SuppressWarnings("unchecked")
  void deleteExistingByName(String name) {
    try {
      String encoded = URLEncoder.encode(name, StandardCharsets.UTF_8);
      HttpRequest searchRequest =
          HttpRequest.newBuilder()
              .uri(
                  URI.create(props.getBaseUrl() + "/api/recipes?search=" + encoded + "&perPage=50"))
              .header("Authorization", "Bearer " + props.getToken())
              .timeout(Duration.ofSeconds(10))
              .GET()
              .build();
      HttpResponse<String> searchResponse =
          http.send(searchRequest, HttpResponse.BodyHandlers.ofString());
      if (searchResponse.statusCode() >= 300) {
        log.warn(
            "MealieService.deleteExistingByName: search failed status={}",
            searchResponse.statusCode());
        return;
      }
      Map<String, Object> page = objectMapper.readValue(searchResponse.body(), Map.class);
      Object items = page.get("items");
      if (!(items instanceof List<?> list)) return;
      for (Object item : list) {
        if (!(item instanceof Map<?, ?> recipe)) continue;
        String recipeName = (String) ((Map<String, Object>) recipe).get("name");
        String recipeSlug = (String) ((Map<String, Object>) recipe).get("slug");
        if (name.equalsIgnoreCase(recipeName) && recipeSlug != null) {
          log.info("MealieService.deleteExistingByName: deleting slug={}", recipeSlug);
          deleteStub(recipeSlug);
        }
      }
    } catch (Exception e) {
      log.warn("MealieService.deleteExistingByName: error cleaning up: {}", e.getMessage());
    }
  }

  @SuppressWarnings("unchecked")
  private String fetchRecipeId(String slug) {
    try {
      HttpRequest req =
          HttpRequest.newBuilder()
              .uri(URI.create(props.getBaseUrl() + "/api/recipes/" + slug))
              .header("Authorization", "Bearer " + props.getToken())
              .timeout(Duration.ofSeconds(10))
              .GET()
              .build();
      HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
      if (resp.statusCode() < 300) {
        Map<String, Object> body = objectMapper.readValue(resp.body(), Map.class);
        Object id = body.get("id");
        if (id instanceof String s) return s;
      }
    } catch (Exception e) {
      log.warn(
          "MealieService.fetchRecipeId: could not fetch id for slug={}: {}", slug, e.getMessage());
    }
    return null;
  }

  @SuppressWarnings("unchecked")
  String buildPatchBody(String recipeJson, String recipeId) throws Exception {
    Map<String, Object> recipe = objectMapper.readValue(recipeJson, Map.class);
    // Strip name/slug — the stub already has the correct values.
    recipe.remove("name");
    recipe.remove("slug");
    // Include the recipe's own UUID so Mealie's name-uniqueness check excludes this recipe.
    if (recipeId != null) {
      recipe.put("id", recipeId);
    }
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
