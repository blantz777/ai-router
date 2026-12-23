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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Dynamic model registry that discovers available models from all configured backends and provides
 * ordered failover resolution at dispatch time.
 *
 * <h2>Thread-safety model</h2>
 *
 * <p><b>Model index</b> — {@code volatile Map<String, List<String>>}.<br>
 * Written only by the refresh thread via a full atomic reference swap. Dispatch threads read the
 * reference once per call (one volatile read) and always see a complete, consistent snapshot —
 * never a partial write.
 *
 * <p><b>Health map</b> — {@code final ConcurrentHashMap<String, AtomicBoolean>}.<br>
 * The map structure is fixed at construction: one {@link AtomicBoolean} per backend, never added or
 * removed. Both the refresh scheduler and dispatch threads update and read the boolean values; all
 * operations are atomic.
 *
 * <p><b>Backend-by-id index</b> — {@code final Map<String, BackendConfig>}.<br>
 * Written once at construction, read-only thereafter; no synchronization needed.
 *
 * <h2>Refresh lifecycle</h2>
 *
 * <ol>
 *   <li>{@link #initialize()} — blocking refresh at startup; all models are known before the first
 *       request is processed.
 *   <li>{@link #refresh()} — periodic refresh (default every 5 minutes); new models added to any
 *       backend appear automatically.
 *   <li>Manual trigger — {@code POST /api/admin/refresh} calls {@link #refresh()} directly so you
 *       don't have to wait for the scheduled cycle.
 * </ol>
 */
@Component
public class BackendRegistry {

  private static final Logger log = LoggerFactory.getLogger(BackendRegistry.class);

  // ── Immutable configuration ───────────────────────────────────────────────

  /** Ordered list of all configured backends (declaration order = failover priority). */
  private final List<BackendEntry> backends;

  /** Fast lookup by backend ID — written once at construction. */
  private final Map<String, BackendEntry> backendById;

  // ── Mutable state — see class-level Javadoc for thread-safety guarantees ─

  /**
   * Model name → ordered list of backend IDs that have that model. Declaration-order is preserved,
   * so failover priority matches config.
   *
   * <p><b>volatile</b>: the refresh thread replaces the entire reference atomically; dispatch
   * threads always see a consistent snapshot.
   */
  private volatile Map<String, List<String>> modelIndex = Collections.emptyMap();

  /**
   * Backend ID → healthy flag. Structure is fixed at construction; only the boolean values change.
   *
   * <p><b>ConcurrentHashMap + AtomicBoolean</b>: safe concurrent reads and writes from both the
   * scheduler and dispatch threads.
   */
  private final ConcurrentHashMap<String, AtomicBoolean> healthMap;

  // ── Infrastructure ────────────────────────────────────────────────────────

  private final HttpClient http;
  private final ObjectMapper mapper = new ObjectMapper();

  private boolean sentInitialUpdate;

  // ── Constructor ───────────────────────────────────────────────────────────

  /**
   * Creates a {@code BackendRegistry} from the given configuration, pre-populating the health map.
   *
   * @param config the bound {@code @ConfigurationProperties} containing all backend definitions
   */
  public BackendRegistry(BackendConfig config) {
    // A blank URL turns a backend off (e.g. cluster.apple.shuttle.url left empty).
    this.backends =
        config.getBackends().stream()
            .filter(b -> b.getUrl() != null && !b.getUrl().isBlank())
            .map(BackendConfig.Entry::toEntry)
            .toList();

    this.backendById =
        backends.stream()
            .collect(Collectors.toUnmodifiableMap(BackendEntry::id, Function.identity()));

    // Pre-populate health map: all backends start healthy.
    // The map structure never changes after this point.
    this.healthMap = new ConcurrentHashMap<>();
    backends.forEach(b -> healthMap.put(b.id(), new AtomicBoolean(true)));

    this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    log.info("BackendRegistry: initialized with {} backends", backends.size());
  }

  // ── Lifecycle ─────────────────────────────────────────────────────────────

  /**
   * Blocking startup refresh — called during Spring context initialization so the model index is
   * populated before the first request arrives.
   */
  @PostConstruct
  public void initialize() {
    log.info("BackendRegistry: running startup model discovery");
    refresh();
  }

  /**
   * Periodic refresh — rebuilds the model index from all backends. Rate is controlled by {@code
   * backends.refresh-interval-ms} (default 5 min).
   *
   * <p>On failure for an individual backend: that backend is marked unhealthy and its models are
   * absent from the new index. Models from healthy backends are always present. The volatile swap
   * is atomic — dispatch threads see either the old complete index or the new complete index, never
   * a mix.
   */
  @Scheduled(fixedRateString = "${backends.refresh-interval-ms:300000}")
  public void refresh() {
    log.debug("BackendRegistry: refreshing model index");
    long start = System.currentTimeMillis();

    // Build into a local map first; only swap after all backends are queried.
    Map<String, List<String>> newIndex = new LinkedHashMap<>();

    for (BackendEntry backend : backends) {
      try {
        List<String> models = discoverModels(backend);
        for (String model : models) {
          newIndex.computeIfAbsent(model, k -> new ArrayList<>()).add(backend.id());
        }
        health(backend.id()).set(true);
        log.debug(
            "BackendRegistry: {} ({}) — {} models discovered",
            backend.id(),
            backend.url(),
            models.size());
      } catch (Exception e) {
        health(backend.id()).set(false);
        lastFailure.put(backend.id(), Instant.now());
        log.warn(
            "BackendRegistry: {} unreachable during refresh — {}", backend.id(), e.getMessage());
        // This backend's models are NOT added to the new index.
        // They become unavailable until the backend recovers.
      }
    }

    // Atomic swap — dispatch threads see the new complete index immediately.
    this.modelIndex = Collections.unmodifiableMap(newIndex);

    long healthy = healthMap.values().stream().filter(AtomicBoolean::get).count();
    if (!sentInitialUpdate || (backends.size() - healthy) > 0) {
      log.info(
          "BackendRegistry: index updated in {}ms — {} distinct models, {}/{} backends healthy",
          System.currentTimeMillis() - start,
          newIndex.size(),
          healthy,
          backends.size());
      sentInitialUpdate = true;
    }
  }

  // ── Dispatch support ──────────────────────────────────────────────────────

  /**
   * Returns the ordered list of healthy backends that have {@code modelName}, in failover-priority
   * order (declaration order in properties).
   *
   * <p>Called once per dispatch. Uses a single volatile read of {@link #modelIndex} to get a
   * consistent snapshot, then filters by health.
   *
   * @param modelName the exact model name from the inbound request
   * @return ordered list of healthy backends; empty if model is unknown or all backends that have
   *     it are currently unhealthy
   */
  public List<BackendEntry> resolve(@Nullable String modelName) {
    // One volatile read — consistent snapshot for this entire call.
    Map<String, List<String>> idx = modelIndex;
    List<String> ids = idx.get(modelName);
    if (ids == null || ids.isEmpty()) return List.of();

    return ids.stream()
        .filter(
            id -> {
              AtomicBoolean h = healthMap.get(id);
              return h != null && h.get();
            })
        .map(backendById::get)
        .filter(Objects::nonNull)
        // The backend whose default-model matches is the designated primary for this
        // model — it has the model warm in memory.  All others are fallback, keeping
        // their original configured priority order among themselves.
        .sorted(
            (a, b) -> {
              boolean aIsPrimary = Objects.equals(modelName, a.defaultModel());
              boolean bIsPrimary = Objects.equals(modelName, b.defaultModel());
              if (aIsPrimary == bIsPrimary) return 0;
              return aIsPrimary ? -1 : 1;
            })
        .toList();
  }

  /**
   * Immediately marks a backend as unhealthy.
   *
   * <p>Called by {@code RegistryDispatcher} when a request to a backend fails at dispatch time
   * (i.e. the backend went down between refresh cycles). The next refresh cycle will either restore
   * the healthy flag (if the backend recovered) or leave it false (if it's still down).
   *
   * @param backendId the ID of the backend that failed
   */
  public void markUnhealthy(String backendId) {
    AtomicBoolean flag = healthMap.get(backendId);
    if (flag != null) {
      lastFailure.put(backendId, Instant.now());
      if (flag.getAndSet(false)) {
        log.warn("BackendRegistry: marked '{}' unhealthy (dispatch failure)", backendId);
      }
    }
  }

  /**
   * Marks a backend healthy again, as the health monitor does when it answers (Ai-router#17).
   *
   * @param backendId the backend's id
   * @return whether it was unhealthy before
   */
  public boolean markHealthy(String backendId) {
    AtomicBoolean flag = healthMap.get(backendId);
    return flag != null && !flag.getAndSet(true);
  }

  /**
   * Whether a backend is currently marked healthy.
   *
   * @param backendId the backend's id
   * @return {@code false} for an unhealthy or unknown backend
   */
  public boolean isHealthy(String backendId) {
    AtomicBoolean flag = healthMap.get(backendId);
    return flag != null && flag.get();
  }

  /**
   * Records what the health monitor read from a backend's {@code /api/ps}.
   *
   * @param backendId the backend's id
   * @param loaded the models loaded on its node
   */
  public void recordLoaded(String backendId, List<String> loaded) {
    loadedModels.put(backendId, new Loaded(List.copyOf(loaded), Instant.now()));
  }

  /**
   * Each backend's state for {@code /api/admin/health}: healthy, the models its node had loaded at
   * the last probe and when, and its last failure.
   *
   * @return backend id → details, in declaration order
   */
  public Map<String, Map<String, Object>> healthDetails() {
    Map<String, Map<String, Object>> out = new LinkedHashMap<>();
    for (BackendEntry b : backends) {
      Map<String, Object> d = new LinkedHashMap<>();
      d.put("healthy", isHealthy(b.id()));
      Loaded l = loadedModels.get(b.id());
      if (l != null) {
        d.put("loaded", l.models());
        d.put("modelLoaded", l.models().contains(b.defaultModel()));
        d.put("probedAt", l.at().toString());
      }
      Instant f = lastFailure.get(b.id());
      if (f != null) d.put("lastFailureAt", f.toString());
      out.put(b.id(), d);
    }
    return out;
  }

  /** The models a node had loaded, and when that was read. */
  private record Loaded(List<String> models, Instant at) {}

  private final Map<String, Loaded> loadedModels = new ConcurrentHashMap<>();
  private final Map<String, Instant> lastFailure = new ConcurrentHashMap<>();

  // ── Informational ─────────────────────────────────────────────────────────

  /**
   * Returns all models currently in the index as {@code {id, description}} pairs, suitable for the
   * {@code GET /v1/models} response.
   *
   * <p>Uses a single volatile read so the returned list is consistent.
   *
   * @return list of {@code [id, label]} pairs for all known models
   */
  public List<String[]> allModels() {
    Map<String, List<String>> idx = modelIndex;
    return idx.entrySet().stream()
        .map(
            e -> {
              String modelName = e.getKey();
              // Prefer the backend that designates this model as its default
              // (same logic as resolve()); fall back to the first listed backend.
              String primaryId =
                  e.getValue().stream()
                      .filter(
                          id -> {
                            BackendEntry b = backendById.get(id);
                            return b != null && modelName.equals(b.defaultModel());
                          })
                      .findFirst()
                      .orElse(e.getValue().getFirst());
              BackendEntry b = backendById.get(primaryId);
              String label = (b != null) ? b.label() : primaryId;
              return new String[] {modelName, label};
            })
        .toList();
  }

  /**
   * Returns all configured backends of type {@code OLLAMA}, in declaration order. Used by {@link
   * net.blantz.airouter.registry.ModelWarmupService} to build the warmup task list.
   *
   * @return ordered list of Ollama backends
   */
  public List<BackendEntry> ollamaBackends() {
    return backends.stream().filter(b -> b.type() == BackendType.OLLAMA).toList();
  }

  /**
   * Returns the first healthy backend configured with the given {@code role}, or empty if none is
   * configured or all configured backends with that role are currently unhealthy.
   *
   * <p>Used for roles like {@code "vision"} that are looked up directly by role rather than by
   * model name, since the client-facing alias (e.g. {@code "vision"}) never appears in {@link
   * #modelIndex} — only the backend's real model name does.
   *
   * @param role the backend role to search for
   * @return the first matching healthy backend, or {@link Optional#empty()}
   */
  public Optional<BackendEntry> findByRole(String role) {
    return backends.stream()
        .filter(b -> role.equals(b.role()))
        .filter(
            b -> {
              AtomicBoolean h = healthMap.get(b.id());
              return h != null && h.get();
            })
        .findFirst();
  }

  /**
   * Returns every healthy backend configured with the given {@code role}, in failover-priority
   * order, for routes that choose among several (the {@code apple} route picks by prompt size).
   *
   * @param role the backend role to search for
   * @return the matching healthy backends; empty if none
   */
  public List<BackendEntry> findAllByRole(String role) {
    return backends.stream()
        .filter(b -> role.equals(b.role()))
        .filter(
            b -> {
              AtomicBoolean h = healthMap.get(b.id());
              return h != null && h.get();
            })
        .toList();
  }

  /**
   * Returns an unmodifiable view of all configured backends, in declaration order.
   *
   * @return all configured backends
   */
  public List<BackendEntry> allBackends() {
    return backends;
  }

  /**
   * Returns the current health status of all backends. Useful for the admin refresh endpoint and
   * health dashboards.
   *
   * @return map of backend ID → healthy flag (snapshot at time of call)
   */
  public Map<String, Boolean> healthSnapshot() {
    return healthMap.entrySet().stream()
        .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, e -> e.getValue().get()));
  }

  // ── Model discovery ───────────────────────────────────────────────────────

  private AtomicBoolean health(final String id) {
    return Objects.requireNonNull(healthMap.get(id), "every backend has a health flag");
  }

  private List<String> discoverModels(BackendEntry backend) throws Exception {
    List<String> found = discoverAllModels(backend);
    return backend.models().isEmpty()
        ? found
        : found.stream().filter(backend.models()::contains).toList();
  }

  private List<String> discoverAllModels(BackendEntry backend) throws Exception {
    return switch (backend.type()) {
      case OLLAMA -> discoverOllamaModels(backend);
      case OPENAI -> discoverOpenAiModels(backend);
      case ANTHROPIC -> discoverOpenAiModels(backend); // same response shape
      case GEMINI -> discoverGeminiModels(backend);
    };
  }

  /** Ollama: {@code GET /api/tags} → {@code {"models":[{"name":"llama3.2",...}]}} */
  private List<String> discoverOllamaModels(BackendEntry backend) throws Exception {
    HttpRequest req =
        HttpRequest.newBuilder()
            .uri(URI.create(backend.url() + "/api/tags"))
            .timeout(Duration.ofSeconds(10))
            .GET()
            .build();
    HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
    if (resp.statusCode() != 200) {
      throw new RuntimeException("HTTP " + resp.statusCode());
    }
    JsonNode root = mapper.readTree(resp.body());
    List<String> names = new ArrayList<>();
    root.path("models")
        .forEach(
            m -> {
              String name = m.path("name").asText();
              if (!name.isBlank()) names.add(name);
              String family = m.path("details").path("family").asText("");
              // /api/tags carries each model's details; /api/show only when it doesn't.
              if (!family.isBlank()) {
                net.blantz.airouter.effort.ModelFamilies.record(name, family);
              } else if (!name.isBlank() && !net.blantz.airouter.effort.ModelFamilies.known(name)) {
                net.blantz.airouter.effort.ModelFamilies.record(name, showFamily(backend, name));
              }
            });
    return names;
  }

  /**
   * A model's family from Ollama's {@code /api/show} ({@code details.family}), or {@code ""} when
   * the node doesn't say (Ai-router#25: gpt-oss is known by its family, not its name).
   */
  private String showFamily(BackendEntry backend, String model) {
    try {
      HttpRequest req =
          HttpRequest.newBuilder()
              .uri(URI.create(backend.url() + "/api/show"))
              .timeout(Duration.ofSeconds(10))
              .header("Content-Type", "application/json")
              .POST(
                  HttpRequest.BodyPublishers.ofString(
                      mapper.createObjectNode().put("model", model).toString()))
              .build();
      HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
      return resp.statusCode() == 200
          ? mapper.readTree(resp.body()).path("details").path("family").asText("")
          : "";
    } catch (java.io.IOException e) {
      return "";
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return "";
    }
  }

  /**
   * OpenAI / Anthropic: {@code GET /v1/models} → {@code {"data":[{"id":"..."}]}} Anthropic uses the
   * same response shape as OpenAI for model listing.
   */
  private List<String> discoverOpenAiModels(BackendEntry backend) throws Exception {
    HttpRequest.Builder builder =
        HttpRequest.newBuilder()
            .uri(URI.create(backend.url() + "/v1/models"))
            .timeout(Duration.ofSeconds(10))
            .GET();
    if (!backend.apiKey().isBlank()) {
      if (backend.type() == BackendType.ANTHROPIC) {
        builder.header("x-api-key", backend.apiKey());
        builder.header("anthropic-version", "2023-06-01");
      } else {
        builder.header("Authorization", "Bearer " + backend.apiKey());
      }
    }
    HttpResponse<String> resp = http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    if (resp.statusCode() != 200) {
      throw new RuntimeException("HTTP " + resp.statusCode());
    }
    JsonNode root = mapper.readTree(resp.body());
    List<String> names = new ArrayList<>();
    root.path("data")
        .forEach(
            m -> {
              String id = m.path("id").asText();
              if (!id.isBlank()) names.add(id);
            });
    return names;
  }

  /**
   * Gemini: {@code GET /v1beta/models?key={apiKey}} → {@code
   * {"models":[{"name":"models/gemini-2.0-flash",...}]}} The {@code models/} prefix is stripped
   * from each name.
   */
  private List<String> discoverGeminiModels(BackendEntry backend) throws Exception {
    String url = backend.url() + "/v1beta/models";
    if (!backend.apiKey().isBlank()) {
      url += "?key=" + backend.apiKey();
    }
    HttpRequest req =
        HttpRequest.newBuilder().uri(URI.create(url)).timeout(Duration.ofSeconds(10)).GET().build();
    HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
    if (resp.statusCode() != 200) {
      throw new RuntimeException("HTTP " + resp.statusCode());
    }
    JsonNode root = mapper.readTree(resp.body());
    List<String> names = new ArrayList<>();
    root.path("models")
        .forEach(
            m -> {
              String name = m.path("name").asText(); // "models/gemini-2.0-flash"
              if (name.contains("/")) name = name.substring(name.lastIndexOf('/') + 1);
              if (!name.isBlank()) names.add(name);
            });
    return names;
  }
}
