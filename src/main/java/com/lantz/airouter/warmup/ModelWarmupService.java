package com.lantz.airouter.warmup;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.onnx.allminilml6v2.AllMiniLmL6V2EmbeddingModel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Fires once after the Spring context is fully started and warms up every
 * model in the cluster, plus the ONNX embedding model.
 *
 * Why this matters
 * ────────────────
 * Ollama loads a model from disk into GPU/CPU memory on the first inference
 * call. For llama3.1:8b this takes 5–15 s; for 32B+ models it can be 30–60 s.
 * Until the model is loaded, every user request blocks on that startup cost.
 *
 * Each warmup request is sent with "keep_alive": -1, which instructs Ollama
 * to keep the model in memory indefinitely (until the Ollama process restarts
 * or the machine is rebooted). Without this, Ollama evicts idle models after
 * 5 minutes and the cold-start cost reappears.
 *
 * The AllMiniLmL6V2EmbeddingModel (ONNX) initialises its native JNI runtime
 * on first use, not at construction time. A dummy embed() call here pays that
 * cost once at startup rather than on the first user request.
 *
 * All warmup calls run in parallel on a dedicated thread pool so total startup
 * overhead is bounded by the slowest single node, not their sum.
 */
@Component
public class ModelWarmupService {

    private static final Logger log = LoggerFactory.getLogger(ModelWarmupService.class);

    // The single warmup message sent to each model. Short enough to be fast,
    // long enough to exercise the model's tokeniser and generate a real response.
    private static final String WARMUP_PROMPT = "Hello";

    @Value("${langchain4j.ollama.chat-model.base-url}")
    private String fastUrl;
    @Value("${langchain4j.ollama.chat-model.model-name}")
    private String fastModel;

    @Value("${cluster.macpro.url}")    private String macProUrl;
    @Value("${cluster.macpro.model}")  private String macProModel;

    @Value("${cluster.mini1.url}")     private String mini1Url;
    @Value("${cluster.mini1.model}")   private String mini1Model;

    @Value("${cluster.mini2.url}")     private String mini2Url;
    @Value("${cluster.mini2.model}")   private String mini2Model;

    @Value("${cluster.mini3.url}")     private String mini3Url;
    @Value("${cluster.mini3.model}")   private String mini3Model;

    @Value("${cluster.image.url}")     private String imageUrl;
    @Value("${cluster.image.model}")   private String imageModel;

    private final ObjectMapper mapper = new ObjectMapper();

    @EventListener(ApplicationReadyEvent.class)
    public void warmUp() {
        log.info("ModelWarmup: starting parallel warmup of all cluster nodes");
        long start = System.currentTimeMillis();

        // All Ollama model endpoints — label → [url, model]
        Map<String, String[]> nodes = new LinkedHashMap<>();
        nodes.put("FastAgent/RagAgent (" + fastModel + ")",    new String[]{fastUrl,    fastModel});
        nodes.put("PlannerAgent (" + macProModel + ")",        new String[]{macProUrl,  macProModel});
        nodes.put("Critic1Agent (" + mini1Model + ")",         new String[]{mini1Url,   mini1Model});
        nodes.put("Critic2Agent (" + mini2Model + ")",         new String[]{mini2Url,   mini2Model});
        nodes.put("CoderAgent (" + mini3Model + ")",           new String[]{mini3Url,   mini3Model});

        ExecutorService executor = Executors.newFixedThreadPool(nodes.size() + 2); // +1 ONNX, +1 image

        // Warm up ONNX embedding model on its own thread
        CompletableFuture<Void> onnxFuture = CompletableFuture.runAsync(() -> {
            log.info("ModelWarmup: pre-initialising ONNX embedding model (AllMiniLmL6V2)");
            try {
                long t = System.currentTimeMillis();
                AllMiniLmL6V2EmbeddingModel model = new AllMiniLmL6V2EmbeddingModel();
                model.embed(TextSegment.from("warmup"));
                log.info("ModelWarmup: ONNX ready in {}ms", System.currentTimeMillis() - t);
            } catch (Exception e) {
                log.warn("ModelWarmup: ONNX warmup failed — {}", e.getMessage());
            }
        }, executor);

        // Warm up each Ollama node in parallel
        HttpClient http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .executor(executor)
                .build();

        var modelFutures = nodes.entrySet().stream().map(entry -> {
            String label  = entry.getKey();
            String url    = entry.getValue()[0];
            String model  = entry.getValue()[1];
            return CompletableFuture.runAsync(() -> warmUpModel(http, label, url, model), executor);
        }).toArray(CompletableFuture[]::new);

        // Warm up the image model via /api/generate (not /api/chat)
        CompletableFuture<Void> imageFuture = CompletableFuture.runAsync(
                () -> warmUpImageModel(http), executor);

        // Wait for everything — do not block server startup (this runs in a background thread
        // spawned by the event system), but log completion so we know when the cluster is ready.
        var all = new CompletableFuture[modelFutures.length + 2]; // +1 ONNX, +1 image
        all[0] = onnxFuture;
        all[1] = imageFuture;
        System.arraycopy(modelFutures, 0, all, 2, modelFutures.length);
        CompletableFuture.allOf(all)
                .whenComplete((v, ex) -> {
                    log.info("ModelWarmup: all nodes ready in {}ms",
                            System.currentTimeMillis() - start);
                    executor.shutdown();
                });
    }

    /**
     * Warms up the image generation model via Ollama's /api/generate endpoint.
     * Image models use /api/generate (not /api/chat), so they need a separate warmup.
     * We send keep_alive=-1 with an empty prompt to load the model into GPU memory
     * without generating an actual image (which would take 60-90 seconds).
     */
    private void warmUpImageModel(HttpClient http) {
        long t = System.currentTimeMillis();
        String label = "ImageModel (" + imageModel + ")";
        try {
            ObjectNode body = mapper.createObjectNode();
            body.put("model",      imageModel);
            body.put("prompt",     "");        // empty prompt — loads the model without generating
            body.put("stream",     false);
            body.put("keep_alive", -1);

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(imageUrl + "/api/generate"))
                    .header("Content-Type", "application/json; charset=utf-8")
                    .timeout(Duration.ofMinutes(3))
                    .version(java.net.http.HttpClient.Version.HTTP_1_1)
                    .POST(HttpRequest.BodyPublishers.ofString(
                            mapper.writeValueAsString(body),
                            java.nio.charset.StandardCharsets.UTF_8))
                    .build();

            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() == 200) {
                log.info("ModelWarmup: {} ready in {}ms", label, System.currentTimeMillis() - t);
            } else {
                log.warn("ModelWarmup: {} returned HTTP {} in {}ms — {}",
                        label, response.statusCode(), System.currentTimeMillis() - t,
                        response.body().substring(0, Math.min(200, response.body().length())));
            }
        } catch (Exception e) {
            log.warn("ModelWarmup: {} failed after {}ms — {}", label, System.currentTimeMillis() - t, e.getMessage());
        }
    }

    /**
     * Sends a minimal chat request with keep_alive=-1 to the given Ollama endpoint.
     * The -1 value tells Ollama to keep the model in memory indefinitely, preventing
     * the 5-minute idle eviction that causes cold-start latency on subsequent requests.
     */
    private void warmUpModel(HttpClient http, String label, String baseUrl, String modelName) {
        long t = System.currentTimeMillis();
        try {
            // Build /api/chat request
            ObjectNode message = mapper.createObjectNode();
            message.put("role", "user");
            message.put("content", WARMUP_PROMPT);

            ArrayNode messages = mapper.createArrayNode();
            messages.add(message);

            ObjectNode body = mapper.createObjectNode();
            body.put("model",      modelName);
            body.set("messages",   messages);
            body.put("stream",     false);
            body.put("keep_alive", -1);   // keep loaded indefinitely

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + "/api/chat"))
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofMinutes(3))   // large models take time to load
                    .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)))
                    .build();

            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() == 200) {
                log.info("ModelWarmup: {} ready in {}ms", label, System.currentTimeMillis() - t);
            } else {
                log.warn("ModelWarmup: {} returned HTTP {} in {}ms — {}",
                        label, response.statusCode(), System.currentTimeMillis() - t,
                        response.body().substring(0, Math.min(200, response.body().length())));
            }
        } catch (Exception e) {
            log.warn("ModelWarmup: {} failed after {}ms — {}",
                    label, System.currentTimeMillis() - t, e.getMessage());
        }
    }
}
