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
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Probes every Ollama backend's {@code /api/ps} every {@code backends.health.interval-ms} (30 s;
 * Ai-router#17), between the registry's five-minute model discovery:
 *
 * <ul>
 *   <li>a node that doesn't answer two probes in a row is marked unhealthy (one slow answer doesn't
 *       take a working node out; a dispatch failure marks it at once, {@link Connectivity});
 *   <li>an unhealthy backend that answers is marked healthy again and the model index refreshed, so
 *       it is back within one probe instead of the next discovery;
 *   <li>a reachable node that no longer has a backend's model loaded (Ollama or the machine
 *       restarted; the startup warmup keeps every model loaded with {@code keep_alive -1}) gets the
 *       model warmed again ({@link ModelWarmupService#rewarm}), at most once per {@code
 *       backends.health.rewarm-after} (10 min) per backend, and only when the node has the model. A
 *       model someone unloaded on purpose ({@link #hold}) is left alone until {@link #resume}.
 * </ul>
 *
 * <p>What each node had loaded is in {@code /api/admin/health}. {@code
 * backends.health.enabled=false} turns the probes off.
 */
@Component
// The @Value fields keep their defaults for monitors built without Spring (tests); Spring sets
// them.
@SuppressWarnings("PMD.ImmutableField")
public class BackendHealthMonitor {

  private static final Logger log = LoggerFactory.getLogger(BackendHealthMonitor.class);

  private final BackendRegistry registry;
  private final ModelWarmupService warmup;
  private final HttpClient http;
  private final ObjectMapper mapper = new ObjectMapper();
  private final Map<String, Instant> lastRewarm = new ConcurrentHashMap<>();
  private final Map<String, Integer> missed = new ConcurrentHashMap<>();

  /**
   * Node URL and model of each model unloaded on purpose, with how many holds are on it ({@link
   * #hold}); not warmed again while one remains.
   */
  private final Map<String, Integer> held = new ConcurrentHashMap<>();

  /** Probes in a row a node must miss before it is marked unhealthy. */
  static final int MISSES = 2;

  private final Clock clock;

  /** Ollama's loaded-model metrics, fed from each probe's {@code /api/ps} (Ai-router#1). */
  private OllamaPsMetrics psMetrics;

  @Value("${backends.health.enabled:true}")
  private boolean enabled = true;

  @Value("${backends.health.rewarm-after:PT10M}")
  private Duration rewarmAfter = Duration.ofMinutes(10);

  @Value("${backends.health.rewarm:true}")
  private boolean rewarm = true;

  /**
   * Creates the monitor.
   *
   * @param registry backend health and model index
   * @param warmup loads a model again
   */
  @Autowired
  public BackendHealthMonitor(final BackendRegistry registry, final ModelWarmupService warmup) {
    this(
        registry,
        warmup,
        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build(),
        Clock.systemUTC());
  }

  /**
   * Creates the monitor with its own client and clock (tests).
   *
   * @param registry backend health and model index
   * @param warmup loads a model again
   * @param http the client the probes use
   * @param clock the clock the rewarm interval is measured by
   */
  BackendHealthMonitor(
      final BackendRegistry registry,
      final ModelWarmupService warmup,
      final HttpClient http,
      final Clock clock) {
    this.registry = registry;
    this.warmup = warmup;
    this.http = http;
    this.clock = clock;
  }

  /**
   * Feeds each probe's {@code /api/ps} answer to the Ollama metrics.
   *
   * @param psMetrics the metrics
   */
  @Autowired(required = false)
  public void setPsMetrics(final OllamaPsMetrics psMetrics) {
    this.psMetrics = psMetrics;
  }

  /** One round of probes. */
  @Scheduled(
      initialDelayString = "${backends.health.initial-delay-ms:60000}",
      fixedDelayString = "${backends.health.interval-ms:30000}")
  public void probe() {
    if (!enabled) return;
    boolean recovered = false;
    final Map<String, Optional<List<String>>> byUrl = new ConcurrentHashMap<>();
    final List<BackendEntry> toWarm = new ArrayList<>();
    for (final BackendEntry b : registry.ollamaBackends()) {
      final Optional<List<String>> loaded = byUrl.computeIfAbsent(b.url(), this::loadedModels);
      if (loaded.isEmpty()) {
        if (missed.merge(b.id(), 1, Integer::sum) >= MISSES) {
          if (registry.isHealthy(b.id())) {
            log.warn("Health: {} ({}) didn't answer /api/ps — marked unhealthy", b.id(), b.url());
          }
          registry.markUnhealthy(b.id());
        }
        continue;
      }
      missed.remove(b.id());
      registry.recordLoaded(b.id(), loaded.get());
      if (registry.markHealthy(b.id())) {
        log.info("Health: {} answers again — back in routing", b.id());
        recovered = true;
      }
      if (rewarm
          && !b.defaultModel().isBlank()
          && !loaded.get().contains(b.defaultModel())
          && !held(b.url(), b.defaultModel())
          && toWarm.stream()
              .noneMatch(
                  w -> w.url().equals(b.url()) && w.defaultModel().equals(b.defaultModel()))) {
        toWarm.add(b);
      }
    }
    if (recovered) registry.refresh();
    for (final BackendEntry b : toWarm) {
      maybeRewarm(b);
    }
  }

  /**
   * Leaves a model unloaded: the caller took it out of a node's memory on purpose (the music
   * endpoint makes room for a song), so the probes don't warm it again until {@link #resume}.
   *
   * @param url the node's base URL
   * @param model the model's name
   */
  public void hold(final String url, final String model) {
    held.merge(key(url, model), 1, Integer::sum);
  }

  /**
   * Ends one {@link #hold}. Once none is left on the model, the probes warm it again when it isn't
   * loaded. Songs and pictures can each hold the same model: it stays out until both are done.
   *
   * @param url the node's base URL
   * @param model the model's name
   */
  public void resume(final String url, final String model) {
    held.computeIfPresent(key(url, model), (k, n) -> n > 1 ? n - 1 : null);
  }

  /**
   * Whether a {@link #hold} is on the model.
   *
   * @param url the node's base URL
   * @param model the model's name
   * @return true while at least one hold has not been ended
   */
  public boolean held(final String url, final String model) {
    return held.containsKey(key(url, model));
  }

  private static String key(final String url, final String model) {
    return url + '|' + model;
  }

  private void maybeRewarm(final BackendEntry b) {
    // Only a model the node has (a backend whose model is gone or misnamed would load nothing).
    if (registry.resolve(b.defaultModel()).stream().noneMatch(e -> e.id().equals(b.id()))) return;
    final Instant now = clock.instant();
    final Instant last = lastRewarm.get(b.id());
    if (last != null && last.plus(rewarmAfter).isAfter(now)) return;
    lastRewarm.put(b.id(), now);
    warmup.rewarm(b);
  }

  /**
   * The models a node has loaded, from {@code /api/ps}.
   *
   * @param url the node's base URL
   * @return the model names, or empty when the node didn't answer
   */
  Optional<List<String>> loadedModels(final String url) {
    try {
      final HttpResponse<String> resp =
          http.send(
              HttpRequest.newBuilder(URI.create(url + "/api/ps"))
                  .timeout(Duration.ofSeconds(5))
                  .GET()
                  .build(),
              HttpResponse.BodyHandlers.ofString());
      if (resp.statusCode() != 200) {
        missed(url);
        return Optional.empty();
      }
      final JsonNode root = mapper.readTree(resp.body());
      final List<String> names = new ArrayList<>();
      root.path("models").forEach(m -> names.add(m.path("name").asText()));
      if (psMetrics != null) psMetrics.seen(url, root);
      return Optional.of(names);
    } catch (IOException | IllegalArgumentException e) {
      log.debug("Health: {}/api/ps failed — {}", url, e.toString());
      missed(url);
      return Optional.empty();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      missed(url);
      return Optional.empty();
    }
  }

  private void missed(final String url) {
    if (psMetrics != null) psMetrics.missed(url);
  }
}
