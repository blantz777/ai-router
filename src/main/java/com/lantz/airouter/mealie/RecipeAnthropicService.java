package com.lantz.airouter.mealie;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

/**
 * Generates complete recipe JSON from a free-text description by calling an Anthropic-compatible
 * endpoint (typically the {@code brainiac} route on this router itself) with a strict JSON-only
 * prompt template.
 */
@Service
public class RecipeAnthropicService {

  private static final String USER_TEMPLATE =
      """
            Generate a complete, detailed recipe for: %s

            You MUST respond with ONLY a raw JSON object — no preamble, no explanation, no markdown, no backticks. \
            Start your response with { and end with }.

            Required JSON fields (all values must be real content for THIS recipe, not placeholders):
            - "name": the recipe name
            - "description": an appetizing 1-2 sentence description
            - "recipeYield": e.g. "4 servings"
            - "totalTime": ISO 8601 duration, e.g. "PT1H30M"
            - "prepTime": ISO 8601 duration
            - "performTime": ISO 8601 duration (cook time)
            - "recipeCategory": array of category strings
            - "tags": array of relevant tag strings
            - "recipeIngredient": array of ingredient strings (full list, with quantities)
            - "recipeInstructions": array of step objects, each with "id" (string), "type": "HowToStep", and "text" (the full step). Include ALL steps needed to complete the recipe.
            - "nutrition": object with "calories", "proteinContent", "carbohydrateContent", "fatContent"
            - "notes": array of objects with "id", "title", and "text" for tips or variations

            YOUR ENTIRE RESPONSE MUST BE THE JSON OBJECT AND NOTHING ELSE.
            """;

  private final HttpClient http;
  private final MealieProperties props;
  private final ObjectMapper objectMapper;

  /**
   * Creates the service with the Anthropic connection properties and shared Jackson mapper.
   *
   * @param props Anthropic endpoint URL, API key, model, and max-tokens, bound from {@code
   *     mealie.*} properties
   * @param objectMapper shared Jackson mapper
   */
  public RecipeAnthropicService(MealieProperties props, ObjectMapper objectMapper) {
    this.props = props;
    this.objectMapper = objectMapper;
    this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
  }

  /**
   * Asks the configured Anthropic-compatible endpoint to generate a complete recipe as JSON.
   *
   * @param prompt free-text description of the recipe to generate (or a video/audio transcript)
   * @return the recipe as a raw JSON object string, with any prose or markdown fences stripped
   * @throws Exception if the HTTP call fails, returns a non-200 status, or contains no text block
   */
  @SuppressWarnings("unchecked")
  public String generateRecipeJson(String prompt) throws Exception {
    String userMessage = USER_TEMPLATE.formatted(prompt);
    String body =
        objectMapper.writeValueAsString(
            Map.of(
                "model", props.getAnthropicModel(),
                "max_tokens", props.getAnthropicMaxTokens(),
                "messages", List.of(Map.of("role", "user", "content", userMessage))));

    HttpRequest request =
        HttpRequest.newBuilder()
            .uri(URI.create(props.getAnthropicUrl()))
            .header("x-api-key", props.getAnthropicApiKey())
            .header("anthropic-version", "2023-06-01")
            .header("Content-Type", "application/json")
            .timeout(Duration.ofSeconds(60))
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build();

    HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
    if (response.statusCode() != 200) {
      String excerpt = response.body().substring(0, Math.min(300, response.body().length()));
      throw new RuntimeException("Anthropic API error (" + response.statusCode() + "): " + excerpt);
    }

    Map<?, ?> responseMap = objectMapper.readValue(response.body(), Map.class);
    List<Map<String, Object>> content = (List<Map<String, Object>>) responseMap.get("content");
    if (content == null || content.isEmpty()) {
      throw new RuntimeException("Empty content from Anthropic");
    }

    String text =
        content.stream()
            .filter(b -> "text".equals(b.get("type")))
            .map(b -> (String) b.get("text"))
            .findFirst()
            .orElseThrow(() -> new RuntimeException("No text block in Anthropic response"));

    return extractJson(text);
  }

  // Extract the JSON object from the model response, tolerating prose, markdown fences,
  // and chain-of-thought text that precedes or follows the actual JSON.
  static String extractJson(String text) {
    String trimmed = text.strip();

    // Strip ```...``` fences first
    if (trimmed.startsWith("```")) {
      int firstNewline = trimmed.indexOf('\n');
      int lastFence = trimmed.lastIndexOf("```");
      if (firstNewline > 0 && lastFence > firstNewline) {
        trimmed = trimmed.substring(firstNewline + 1, lastFence).strip();
      }
    }

    // Find the outermost { ... } block
    int start = trimmed.indexOf('{');
    int end = trimmed.lastIndexOf('}');
    if (start >= 0 && end > start) {
      return trimmed.substring(start, end + 1);
    }

    return trimmed;
  }
}
