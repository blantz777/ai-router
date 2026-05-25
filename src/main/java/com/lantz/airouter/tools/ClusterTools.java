package com.lantz.airouter.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.langchain4j.agent.tool.Tool;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.UUID;

/**
 * LangChain4j tool methods wired into all @AiService agents.
 *
 * When a user asks an agent to perform an action that maps to one of these methods
 * — e.g. "generate an image of a mountain at sunset" — the agent calls the tool
 * automatically during inference and incorporates the result into its reply.
 *
 * Each method carries a @Tool description that the LLM reads to decide whether
 * to call it. Keep descriptions accurate and specific.
 *
 * Wiring: every @AiService agent that should be capable of calling tools includes
 *   tools = {"clusterTools"}
 * in its annotation.
 *
 * Image generation
 * ────────────────
 * Images are generated via a direct HTTP call to Ollama's /api/generate on the M4 Mini.
 * OllamaImageModel does not exist in langchain4j-ollama:1.0.0-beta1, so we call the
 * underlying Ollama API directly.  The generated PNG is saved under
 * /tmp/ai-router-images/<uuid>.png and the local file path is returned so the
 * agent can describe it to the user.  The directory is created on first use.
 *
 * Config keys (application.properties, cluster.image.*):
 *   cluster.image.url     — Ollama base URL  (e.g. http://10.0.1.251:11434)
 *   cluster.image.model   — model name       (e.g. x/z-image-turbo)
 *   cluster.image.width   — width in pixels  (0 = model default)
 *   cluster.image.height  — height in pixels (0 = model default)
 *   cluster.image.timeout — HTTP timeout     (e.g. 300s)
 */
@Component("clusterTools")
public class ClusterTools {

    private static final Logger log = LoggerFactory.getLogger(ClusterTools.class);
    private static final Path IMAGE_DIR = Path.of("/tmp/ai-router-images");

    @Value("${cluster.image.url}")
    private String imageUrl;

    @Value("${cluster.image.model}")
    private String imageModel;

    @Value("${cluster.image.width:0}")
    private int imageWidth;

    @Value("${cluster.image.height:0}")
    private int imageHeight;

    @Value("${cluster.image.timeout}")
    private String imageTimeout;

    private final ObjectMapper mapper = new ObjectMapper();

    /**
     * Generate an image from a text description using the local Ollama image model
     * running on the M4 Mini (10.0.1.251). The image is saved as a PNG file and
     * the file path is returned. Use this whenever the user asks you to create,
     * draw, or generate an image, picture, illustration, or any visual content.
     *
     * @param prompt Detailed description of the image — subject, style, mood, colours,
     *               composition. The more specific, the better the result.
     * @return Absolute path to the saved PNG file, e.g. /tmp/ai-router-images/abc123.png
     */
    @Tool("Generate an image from a text description using the local Ollama image model on the M4 Mini (10.0.1.251). " +
          "Saves the result as a PNG file and returns the file path. " +
          "Use this when the user asks to create, draw, generate, or visualise anything.")
    public String generateImage(String prompt) {
        if (prompt == null || prompt.isBlank()) {
            throw new IllegalArgumentException("A non-empty image description is required.");
        }

        log.info("ClusterTools.generateImage: model='{}' prompt='{}'", imageModel, prompt);

        // ── Build Ollama /api/generate request ─────────────────────────────────
        ObjectNode requestBody = mapper.createObjectNode();
        requestBody.put("model", imageModel);
        requestBody.put("prompt", prompt);
        requestBody.put("stream", false);

        if (imageWidth > 0 || imageHeight > 0) {
            ObjectNode options = mapper.createObjectNode();
            if (imageWidth  > 0) options.put("width",  imageWidth);
            if (imageHeight > 0) options.put("height", imageHeight);
            requestBody.set("options", options);
        }

        long timeoutSecs = 300;
        if (imageTimeout != null && imageTimeout.endsWith("s")) {
            try {
                timeoutSecs = Long.parseLong(imageTimeout.substring(0, imageTimeout.length() - 1));
            } catch (NumberFormatException ignored) {}
        }

        // ── Send request ───────────────────────────────────────────────────────
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(imageUrl + "/api/generate"))
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(timeoutSecs))
                    .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(requestBody)))
                    .build();

            HttpResponse<String> httpResponse = client.send(request,
                    HttpResponse.BodyHandlers.ofString());

            if (httpResponse.statusCode() != 200) {
                throw new IllegalStateException(
                        "Ollama returned HTTP " + httpResponse.statusCode() + ": " + httpResponse.body());
            }

            // ── Extract base64 PNG from response field ─────────────────────────
            JsonNode responseJson = mapper.readTree(httpResponse.body());
            String base64Data = responseJson.path("response").asText("").strip();

            if (base64Data.isEmpty()) {
                throw new IllegalStateException(
                        "Ollama returned no image data. Ensure '" + imageModel +
                        "' is an image-generation model: ollama pull " + imageModel);
            }

            // Strip data-URL prefix if present (e.g. "data:image/png;base64,...")
            if (base64Data.contains(",")) {
                base64Data = base64Data.substring(base64Data.indexOf(',') + 1);
            }

            // ── Save PNG to disk ───────────────────────────────────────────────
            Files.createDirectories(IMAGE_DIR);
            String filename = "generated_" + UUID.randomUUID() + ".png";
            Path outPath = IMAGE_DIR.resolve(filename);
            Files.write(outPath, Base64.getDecoder().decode(base64Data));

            log.info("ClusterTools.generateImage: saved {} bytes to {}",
                    outPath.toFile().length(), outPath);

            return "Image generated successfully.\n" +
                   "File: " + outPath.toAbsolutePath() + "\n" +
                   "Model: " + imageModel + "\n" +
                   "Prompt: " + prompt;

        } catch (IOException | InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Image generation failed: " + e.getMessage(), e);
        }
    }
}
