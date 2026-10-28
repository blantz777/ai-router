package com.lantz.airouter.mealie;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpClient.Version;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Client for the Mealie recipe-management REST API: imports recipes from a URL and saves
 * AI-generated recipe JSON as new Mealie recipes.
 *
 * <p>{@link #saveRecipe(String)} works around a Mealie slug-uniqueness quirk by creating a
 * temp-named stub recipe first, then {@code PATCH}ing it with the real name and full content — see
 * the inline comments there for why a direct create fails.
 */
@Service
public class MealieService {

  private static final Logger log = LoggerFactory.getLogger(MealieService.class);
  private static final AtomicLong SEQ = new AtomicLong();

  private final HttpClient http;
  private final MealieProperties props;
  private final ObjectMapper objectMapper;

  /**
   * Result of {@link #saveRecipe(String)}.
   *
   * @param slug the saved recipe's slug in Mealie
   * @param name the name it was saved under — the requested name, or e.g. {@code "Pasta (2)"} if
   *     that name was already taken
   */
  public record SavedRecipe(String slug, String name) {}

  /**
   * Creates the service with the Mealie connection properties and shared Jackson mapper.
   *
   * @param props Mealie base URL and API token, bound from {@code mealie.*} properties
   * @param objectMapper shared Jackson mapper
   */
  public MealieService(MealieProperties props, ObjectMapper objectMapper) {
    this.props = props;
    this.objectMapper = objectMapper;
    this.http =
        HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .version(Version.HTTP_1_1)
            .build();
  }

  /**
   * Imports a recipe into Mealie by URL, letting Mealie scrape and parse the page itself.
   *
   * @param url the recipe page URL to import
   * @return the slug of the newly created recipe
   * @throws Exception if the HTTP call fails or Mealie returns a non-2xx status
   */
  public String importFromUrl(String url) throws Exception {
    String body =
        objectMapper.writeValueAsString(
            Map.of("url", url, "includeCategories", true, "includeTags", true));
    HttpRequest request =
        HttpRequest.newBuilder()
            .uri(URI.create(props.getBaseUrl() + "/api/recipes/create/url"))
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

  /**
   * Saves AI-generated recipe JSON as a new Mealie recipe. Never touches existing recipes: if the
   * name is taken, the new one is saved as "Name (2)", "Name (3)", and so on.
   *
   * <p>Creates a temp-named stub recipe, then {@code PATCH}es it with the real name and full
   * content — see the class-level note for why this two-step approach is needed.
   *
   * @param recipeJson the full recipe as JSON (name, ingredients, instructions, etc.)
   * @return the saved recipe's slug and final name
   * @throws Exception if the recipe JSON is invalid or any Mealie API call fails
   */
  @SuppressWarnings("unchecked")
  public SavedRecipe saveRecipe(String recipeJson) throws Exception {
    Map<String, Object> recipeMap = objectMapper.readValue(recipeJson, Map.class);
    Object rawName = recipeMap.get("name");
    if (!(rawName instanceof String requested) || requested.isBlank()) {
      throw new IllegalArgumentException("Recipe must have a name");
    }

    // Keep existing recipes: pick a free name instead of replacing one with the same name.
    String name = uniqueName(requested.strip(), existingNames(requested.strip()));
    recipeMap.put("name", name);
    String namedJson = objectMapper.writeValueAsString(recipeMap);

    // Create stub with a unique temp name so its slug differs from the real name's slug.
    // Mealie's PATCH checks "does a recipe with this name's slug already exist?" against
    // ALL recipes including the stub itself — so if the stub already carries the real name,
    // it always self-conflicts. Using a temp name avoids that; the PATCH then sets the real
    // name and Mealie checks the canonical slug, which uniqueName() above picked to be free.
    String tempName = "tmp-" + SEQ.incrementAndGet() + "-" + name;
    String createBody = objectMapper.writeValueAsString(Map.of("name", tempName));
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
    if (createResponse.statusCode() >= 300) {
      throw new RuntimeException(
          "Mealie API error (" + createResponse.statusCode() + "): " + createResponse.body());
    }
    String tempSlug = createResponse.body().replaceAll("\"", "").trim();

    // PATCH the stub: set real name plus all recipe fields. The temp-name slug is different
    // from the real slug, so Mealie's slug-uniqueness check won't self-conflict.
    // The PATCH response contains the updated recipe (with the new real slug).
    String patchBody = buildPatchBody(namedJson, fetchRecipeId(tempSlug));

    HttpRequest patchRequest =
        HttpRequest.newBuilder()
            .uri(URI.create(props.getBaseUrl() + "/api/recipes/" + tempSlug))
            .header("Authorization", "Bearer " + props.getToken())
            .header("Content-Type", "application/json")
            .timeout(Duration.ofSeconds(30))
            .method("PATCH", HttpRequest.BodyPublishers.ofString(patchBody))
            .build();

    HttpResponse<String> patchResponse =
        http.send(patchRequest, HttpResponse.BodyHandlers.ofString());
    if (patchResponse.statusCode() >= 300) {
      deleteStub(tempSlug);
      throw new RuntimeException(
          "Mealie PATCH error (" + patchResponse.statusCode() + "): " + patchResponse.body());
    }

    // Name change in PATCH causes Mealie to reassign the slug; read it from the response.
    try {
      Map<String, Object> updated = objectMapper.readValue(patchResponse.body(), Map.class);
      Object finalSlug = updated.get("slug");
      if (finalSlug instanceof String s && !s.isBlank()) return new SavedRecipe(s, name);
    } catch (Exception e) {
      log.warn(
          "MealieService.saveRecipe: could not parse PATCH response for slug: {}", e.getMessage());
    }
    return new SavedRecipe(toSlug(name), name);
  }

  /** Returns {@code name}, or the first of "name (2)", "name (3)", ... not in {@code taken}. */
  static String uniqueName(String name, Set<String> taken) {
    if (!taken.contains(name.toLowerCase(Locale.ROOT))) {
      return name;
    }
    int n = 2;
    while (taken.contains((name + " (" + n + ")").toLowerCase(Locale.ROOT))) {
      n++;
    }
    return name + " (" + n + ")";
  }

  /**
   * Lower-cased names of Mealie recipes matching a search for {@code name}. Best-effort: if the
   * search fails, returns an empty set and Mealie's own slug handling takes over.
   */
  @SuppressWarnings("unchecked")
  Set<String> existingNames(String name) {
    Set<String> names = new HashSet<>();
    try {
      String encoded = URLEncoder.encode(name, StandardCharsets.UTF_8);
      HttpRequest searchRequest =
          HttpRequest.newBuilder()
              .uri(
                  URI.create(
                      props.getBaseUrl() + "/api/recipes?search=" + encoded + "&perPage=100"))
              .header("Authorization", "Bearer " + props.getToken())
              .timeout(Duration.ofSeconds(10))
              .GET()
              .build();
      HttpResponse<String> searchResponse =
          http.send(searchRequest, HttpResponse.BodyHandlers.ofString());
      if (searchResponse.statusCode() >= 300) {
        log.warn(
            "MealieService.existingNames: search failed status={}", searchResponse.statusCode());
        return names;
      }
      Map<String, Object> page = objectMapper.readValue(searchResponse.body(), Map.class);
      if (page.get("items") instanceof List<?> list) {
        for (Object item : list) {
          if (item instanceof Map<?, ?> recipe && recipe.get("name") instanceof String n) {
            names.add(n.strip().toLowerCase(Locale.ROOT));
          }
        }
      }
    } catch (Exception e) {
      log.warn("MealieService.existingNames: error searching: {}", e.getMessage());
    }
    return names;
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
    // Keep `name` — we need Mealie to rename from the temp stub name to the real name.
    // Strip `slug` — Mealie derives it from the name after the rename.
    recipe.remove("slug");
    // Strip relationship arrays whose AI-generated UUIDs collide with Mealie's existing
    // category/tag/tool records on their (slug, group_id) unique DB constraint.
    recipe.remove("recipeCategory");
    recipe.remove("tags");
    recipe.remove("tools");
    // Include the recipe's own UUID so Mealie's uniqueness check can identify this recipe.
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

  void uploadRecipeImage(String slug, byte[] imageBytes) throws Exception {
    String boundary = "MealieBoundary" + UUID.randomUUID().toString().replace("-", "");
    ByteArrayOutputStream baos = new ByteArrayOutputStream();
    byte[] crlf = "\r\n".getBytes(StandardCharsets.UTF_8);

    baos.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
    baos.write(
        "Content-Disposition: form-data; name=\"image\"; filename=\"recipe.png\"\r\n"
            .getBytes(StandardCharsets.UTF_8));
    baos.write("Content-Type: image/png\r\n".getBytes(StandardCharsets.UTF_8));
    baos.write(crlf);
    baos.write(imageBytes);
    baos.write(crlf);
    baos.write(("--" + boundary + "\r\n").getBytes(StandardCharsets.UTF_8));
    baos.write(
        "Content-Disposition: form-data; name=\"extension\"\r\n".getBytes(StandardCharsets.UTF_8));
    baos.write(crlf);
    baos.write("png".getBytes(StandardCharsets.UTF_8));
    baos.write(crlf);
    baos.write(("--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));

    HttpRequest request =
        HttpRequest.newBuilder()
            .uri(URI.create(props.getBaseUrl() + "/api/recipes/" + slug + "/image"))
            .header("Authorization", "Bearer " + props.getToken())
            .header("Content-Type", "multipart/form-data; boundary=" + boundary)
            .timeout(Duration.ofSeconds(30))
            .PUT(HttpRequest.BodyPublishers.ofByteArray(baos.toByteArray()))
            .build();

    HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
    if (response.statusCode() >= 300) {
      throw new RuntimeException(
          "Mealie image upload error (" + response.statusCode() + "): " + response.body());
    }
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
