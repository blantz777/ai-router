package com.lantz.airouter.mealie;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

@Service
@ConditionalOnProperty(name = "mealie.enabled", havingValue = "true")
public class MealieService {

    private final HttpClient http;
    private final MealieProperties props;
    private final ObjectMapper objectMapper;

    public MealieService(MealieProperties props, ObjectMapper objectMapper) {
        this.props = props;
        this.objectMapper = objectMapper;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    }

    public String importFromUrl(String url) throws Exception {
        String body = objectMapper.writeValueAsString(Map.of("url", url));
        HttpRequest request =
                HttpRequest.newBuilder()
                        .uri(URI.create(props.getBaseUrl() + "/api/recipes/create-url"))
                        .header("Authorization", "Bearer " + props.getToken())
                        .header("Content-Type", "application/json")
                        .timeout(Duration.ofSeconds(30))
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build();

        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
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
        if (createResponse.statusCode() < 200 || createResponse.statusCode() >= 300) {
            throw new RuntimeException(
                    "Mealie API error (" + createResponse.statusCode() + "): "
                            + createResponse.body());
        }
        // Mealie returns the slug as a quoted JSON string
        String slug = createResponse.body().replaceAll("\"", "").trim();

        // Patch with the full recipe data
        HttpRequest patchRequest =
                HttpRequest.newBuilder()
                        .uri(URI.create(props.getBaseUrl() + "/api/recipes/" + slug))
                        .header("Authorization", "Bearer " + props.getToken())
                        .header("Content-Type", "application/json")
                        .timeout(Duration.ofSeconds(30))
                        .method("PATCH", HttpRequest.BodyPublishers.ofString(recipeJson))
                        .build();

        HttpResponse<String> patchResponse =
                http.send(patchRequest, HttpResponse.BodyHandlers.ofString());
        if (patchResponse.statusCode() < 200 || patchResponse.statusCode() >= 300) {
            throw new RuntimeException(
                    "Mealie PATCH error (" + patchResponse.statusCode() + "): "
                            + patchResponse.body());
        }

        return slug;
    }
}
