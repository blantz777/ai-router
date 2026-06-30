package com.lantz.airouter.mealie;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

@Service
@ConditionalOnProperty(name = "mealie.enabled", havingValue = "true")
public class RecipeAnthropicService {

  private static final String SYSTEM_PROMPT =
      """
            You are a professional chef and recipe writer. Generate a complete, detailed recipe based on the user's request.

            Respond ONLY with a valid JSON object in this exact structure, no markdown, no explanation, no backticks:
            {
              "name": "Recipe Name",
              "description": "A short, appetizing description of the dish",
              "recipeYield": "4 servings",
              "totalTime": "PT45M",
              "prepTime": "PT15M",
              "performTime": "PT30M",
              "recipeCategory": ["Dinner"],
              "tags": ["tag1", "tag2"],
              "recipeIngredient": [
                "1 cup all-purpose flour",
                "2 large eggs"
              ],
              "recipeInstructions": [
                { "id": "1", "type": "HowToStep", "text": "Step one instruction here." },
                { "id": "2", "type": "HowToStep", "text": "Step two instruction here." }
              ],
              "nutrition": {
                "calories": "350 kcal",
                "proteinContent": "25g",
                "carbohydrateContent": "40g",
                "fatContent": "12g"
              },
              "notes": [
                { "id": "1", "title": "Tip", "text": "A helpful tip about this recipe." }
              ]
            }

            Times must use ISO 8601 duration format (PT30M = 30 minutes, PT1H30M = 1 hour 30 minutes).
            Return ONLY the JSON object, nothing else.
            """;

  private final HttpClient http;
  private final MealieProperties props;
  private final ObjectMapper objectMapper;

  public RecipeAnthropicService(MealieProperties props, ObjectMapper objectMapper) {
    this.props = props;
    this.objectMapper = objectMapper;
    this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
  }

  @SuppressWarnings("unchecked")
  public String generateRecipeJson(String prompt) throws Exception {
    String body =
        objectMapper.writeValueAsString(
            Map.of(
                "model", props.getAnthropicModel(),
                "max_tokens", props.getAnthropicMaxTokens(),
                "system", SYSTEM_PROMPT,
                "messages", List.of(Map.of("role", "user", "content", prompt))));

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
