/*
 * Copyright (C) 2026 Brian Lantz
 *
 * This program is free software: you can redistribute it and/or modify it under
 * the terms of the GNU General Public License as published by the Free Software
 * Foundation, either version 3 of the License, or (at your option) any later
 * version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY
 * WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A
 * PARTICULAR PURPOSE. See the GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License along with
 * this program. If not, see <https://www.gnu.org/licenses/>.
 */
package net.blantz.airouter.registry;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.onnx.allminilml6v2.AllMiniLmL6V2EmbeddingModel;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import net.blantz.rag.RagModels;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Fires once after the Spring context is fully started and warms up every configured Ollama model
 * in the cluster, plus the ONNX embedding model.
 *
 * <p>Reads the list of Ollama backends from {@link BackendRegistry#ollamaBackends()} rather than
 * from hard-coded {@code @Value} properties, so adding or removing backends in {@code
 * application.properties} is automatically reflected here.
 *
 * <h2>Why warmup matters</h2>
 *
 * <p>Ollama loads a model from disk into GPU/CPU memory on the first inference call. For 7B models
 * this takes 5–15 s; for 32B+ it can be 30–60 s. Each warmup request is sent with {@code
 * "keep_alive": -1}, which instructs Ollama to keep the model in memory indefinitely, preventing
 * the default 5-minute idle eviction.
 *
 * <p>All warmup calls run in parallel so total overhead is bounded by the slowest single node, not
 * their sum.
 */
@Component
public class ModelWarmupService {

  private static final Logger log = LoggerFactory.getLogger(ModelWarmupService.class);
  private static final String WARMUP_PROMPT = "Hello";

  private final BackendRegistry backendRegistry;
  private final ObjectMapper mapper = new ObjectMapper();

  /** Node URL and model of each model the startup warmup leaves unloaded ({@link #leaveOut}). */
  private final Set<String> leftOut = ConcurrentHashMap.newKeySet();

  @Value("${cluster.image.url}")
  private String imageUrl;

  @Value("${cluster.image.model}")
  private String imageModel;

  /**
   * On a full machine reboot, Ollama and the router start up together, and the very first warmup
   * request can race Ollama's own startup — getting a fast, misleading rejection (e.g. {@code
   * "model is required"}) even though the model is present, moments before Ollama would have
   * answered correctly. A plain router restart (Ollama already running) never hits this, so it only
   * shows up after a reboot.
   */
  @Value("${warmup.retry.max-attempts:3}")
  private int retryMaxAttempts;

  @Value("${warmup.retry.delay-ms:3000}")
  private long retryDelayMs;

  // Package-private setters for the @Value settings, so tests set them without reflection
  // (Ai-router#25).

  void setImageUrl(final String imageUrl) {
    this.imageUrl = imageUrl;
  }

  void setImageModel(final String imageModel) {
    this.imageModel = imageModel;
  }

  void setRetryDelayMs(final long retryDelayMs) {
    this.retryDelayMs = retryDelayMs;
  }

  /**
   * Creates a {@code ModelWarmupService}.
   *
   * @param backendRegistry the registry used to enumerate Ollama backends at startup
   */
  public ModelWarmupService(BackendRegistry backendRegistry) {
    this.backendRegistry = backendRegistry;
  }

  /**
   * Leaves a model out of the startup warmup: something else on its node holds the memory now
   * (Ai-router#41). Whoever asked loads it later with {@link #rewarm}.
   *
   * @param url the node's base URL
   * @param model the model's name
   */
  public void leaveOut(final String url, final String model) {
    leftOut.add(url + "|" + model);
  }

  /**
   * Fires after the Spring context starts and pre-loads all configured Ollama models plus the ONNX
   * embedding model in parallel.
   */
  @EventListener(ApplicationReadyEvent.class)
  public void warmUp() {
    log.info("ModelWarmup: starting parallel warmup of all cluster nodes");
    long start = System.currentTimeMillis();

    List<BackendEntry> ollama = backendRegistry.ollamaBackends();
    // +2 for ONNX thread and image model thread
    ExecutorService executor = Executors.newFixedThreadPool(ollama.size() + 2);

    HttpClient http =
        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).executor(executor).build();

    // Warm up ONNX embedding model
    CompletableFuture<Void> onnxFuture =
        CompletableFuture.runAsync(
            () -> {
              log.info("ModelWarmup: pre-initializing ONNX embedding model (AllMiniLmL6V2)");
              try {
                long t = System.currentTimeMillis();
                AllMiniLmL6V2EmbeddingModel model = RagModels.embeddingModel();
                model.embed(TextSegment.from("warmup"));
                log.info("ModelWarmup: ONNX ready in {}ms", System.currentTimeMillis() - t);
              } catch (Exception e) {
                log.warn("ModelWarmup: ONNX warmup failed — {}", e.getMessage());
              }
            },
            executor);

    // Warm up each unique (url, model) pair — skip duplicates from backends sharing a host+model
    List<CompletableFuture<Void>> modelFutures = new ArrayList<>();
    Set<String> seen = new LinkedHashSet<>();
    for (BackendEntry backend : ollama) {
      if (backend.defaultModel().isBlank()) {
        log.debug("ModelWarmup: skipping backend '{}' — no default-model configured", backend.id());
        continue;
      }
      String dedupKey = backend.url() + "|" + backend.defaultModel();
      if (leftOut.contains(dedupKey)) {
        log.info(
            "ModelWarmup: leaving {} on {} unloaded — its memory is in use",
            backend.defaultModel(),
            backend.url());
        continue;
      }
      if (!seen.add(dedupKey)) {
        log.debug(
            "ModelWarmup: skipping backend '{}' — {} already warming up on {}",
            backend.id(),
            backend.defaultModel(),
            backend.url());
        continue;
      }
      String label = backend.label() + " (" + backend.defaultModel() + ")";
      modelFutures.add(
          CompletableFuture.runAsync(
              () ->
                  warmUpModel(http, label, backend.url(), backend.defaultModel(), backend.numCtx()),
              executor));
    }

    // Warm up the image model via /api/generate
    CompletableFuture<Void> imageFuture =
        CompletableFuture.runAsync(() -> warmUpImageModel(http), executor);

    // Collect all futures
    List<CompletableFuture<Void>> all = new ArrayList<>();
    all.add(onnxFuture);
    all.add(imageFuture);
    all.addAll(modelFutures);

    // Fire-and-forget: the callback only logs and shuts the executor down.
    final CompletableFuture<Void> unused =
        CompletableFuture.allOf(all.toArray(new CompletableFuture[0]))
            .whenComplete(
                (v, ex) -> {
                  log.info(
                      "ModelWarmup: all nodes ready in {}ms", System.currentTimeMillis() - start);
                  executor.shutdown();
                });
  }

  /**
   * Loads one backend's model again, as at startup (Ai-router#17): the health monitor calls it when
   * the node answers but no longer has the model loaded, after a restart of Ollama or the machine.
   * Runs on a virtual thread; the caller doesn't wait.
   *
   * @param backend an Ollama backend with a default model
   */
  public void rewarm(final BackendEntry backend) {
    if (backend.defaultModel().isBlank()) return;
    Thread.ofVirtual()
        .name("rewarm-" + backend.id())
        .start(
            () -> {
              log.info(
                  "ModelWarmup: {} isn't loaded on {} — warming it again",
                  backend.defaultModel(),
                  backend.url());
              warmUpModel(
                  HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build(),
                  backend.label() + " (" + backend.defaultModel() + ")",
                  backend.url(),
                  backend.defaultModel(),
                  backend.numCtx());
            });
  }

  /**
   * Sends a minimal {@code /api/chat} request with {@code keep_alive=-1} to the given Ollama
   * endpoint. The {@code -1} value keeps the model in GPU memory indefinitely, preventing Ollama's
   * 5-minute idle eviction.
   */
  private void warmUpModel(
      HttpClient http, String label, String baseUrl, String modelName, int numCtx) {
    long t = System.currentTimeMillis();
    try {
      ObjectNode message = mapper.createObjectNode();
      message.put("role", "user");
      message.put("content", WARMUP_PROMPT);

      ArrayNode messages = mapper.createArrayNode();
      messages.add(message);

      ObjectNode body = mapper.createObjectNode();
      body.put("model", modelName);
      body.set("messages", messages);
      body.put("stream", false);
      body.put("keep_alive", -1);
      // Load the model with the context size the agents use; without it Ollama loads its
      // default and then reloads on the first real request (~5 s for gpt-oss:120b).
      if (numCtx > 0) body.putObject("options").put("num_ctx", numCtx);

      HttpRequest request =
          HttpRequest.newBuilder()
              .uri(URI.create(baseUrl + "/api/chat"))
              .header("Content-Type", "application/json")
              .timeout(Duration.ofMinutes(10))
              .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)))
              .build();

      HttpResponse<String> response = sendWithRetry(http, request, label);

      if (response.statusCode() == 200) {
        log.info("ModelWarmup: {} ready in {}ms", label, System.currentTimeMillis() - t);
      } else {
        log.warn(
            "ModelWarmup: {} returned HTTP {} in {}ms — {}",
            label,
            response.statusCode(),
            System.currentTimeMillis() - t,
            response.body().substring(0, Math.min(200, response.body().length())));
      }
    } catch (Exception e) {
      log.warn(
          "ModelWarmup: {} failed after {}ms — {}",
          label,
          System.currentTimeMillis() - t,
          e.getMessage());
    }
  }

  /**
   * Sends {@code request} and returns its response, retrying up to {@link #retryMaxAttempts} times
   * (waiting {@link #retryDelayMs} between attempts) when the send throws or the response is not
   * {@code 200}. The last attempt's outcome — response or exception — is always returned or
   * propagated, so a permanent failure still surfaces exactly as before, just after a few extra
   * tries.
   */
  private HttpResponse<String> sendWithRetry(HttpClient http, HttpRequest request, String label)
      throws IOException, InterruptedException {
    int attempt = 1;
    while (true) {
      try {
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() == 200 || attempt >= retryMaxAttempts) {
          return response;
        }
        log.debug(
            "ModelWarmup: {} attempt {}/{} returned HTTP {} — retrying",
            label,
            attempt,
            retryMaxAttempts,
            response.statusCode());
      } catch (IOException e) {
        if (attempt >= retryMaxAttempts) {
          throw e;
        }
        log.debug(
            "ModelWarmup: {} attempt {}/{} failed — {} — retrying",
            label,
            attempt,
            retryMaxAttempts,
            e.getMessage());
      }
      Thread.sleep(retryDelayMs);
      attempt++;
    }
  }

  /**
   * Warms up the image generation model via Ollama's {@code /api/generate} endpoint (image models
   * use generate, not chat). An empty prompt with {@code keep_alive=-1} loads the model without
   * generating an actual image.
   */
  private void warmUpImageModel(HttpClient http) {
    long t = System.currentTimeMillis();
    String label = "ImageModel (" + imageModel + ")";
    try {
      ObjectNode body = mapper.createObjectNode();
      body.put("model", imageModel);
      body.put("prompt", "");
      body.put("stream", false);
      body.put("keep_alive", -1);

      HttpRequest request =
          HttpRequest.newBuilder()
              .uri(URI.create(imageUrl + "/api/generate"))
              .header("Content-Type", "application/json; charset=utf-8")
              .timeout(Duration.ofMinutes(10))
              .version(java.net.http.HttpClient.Version.HTTP_1_1)
              .POST(
                  HttpRequest.BodyPublishers.ofString(
                      mapper.writeValueAsString(body), java.nio.charset.StandardCharsets.UTF_8))
              .build();

      HttpResponse<String> response = sendWithRetry(http, request, label);

      if (response.statusCode() == 200) {
        log.info("ModelWarmup: {} ready in {}ms", label, System.currentTimeMillis() - t);
      } else {
        log.warn(
            "ModelWarmup: {} returned HTTP {} in {}ms — {}",
            label,
            response.statusCode(),
            System.currentTimeMillis() - t,
            response.body().substring(0, Math.min(200, response.body().length())));
      }
    } catch (Exception e) {
      log.warn(
          "ModelWarmup: {} failed after {}ms — {}",
          label,
          System.currentTimeMillis() - t,
          e.getMessage());
    }
  }
}
