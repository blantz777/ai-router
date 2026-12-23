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
package net.blantz.airouter.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import net.blantz.airouter.config.DashboardProperties;
import net.blantz.airouter.plugins.PluginRegistry;
import net.blantz.mcpclient.ExternalMcpRegistry;
import net.blantz.mcpclient.McpClientSupport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Probes all cluster service endpoints in parallel and returns a JSON map of service key → status
 * string. Called by the dashboard page every 30 seconds.
 *
 * <p>The browser cannot directly ping cross-origin endpoints, so the router acts as a health-check
 * proxy to avoid CORS issues on the dashboard.
 *
 * <h2>Entry types</h2>
 *
 * <ul>
 *   <li><strong>Cluster nodes</strong> (Ollama, Qdrant, actuator) — HTTP GET probe; returns {@code
 *       "up"} or {@code "down"}.
 *   <li><strong>External MCP servers</strong> — live {@code listTools()} JSON-RPC round-trip via
 *       {@link net.blantz.mcpclient.McpClientSupport#liveStatus()}; returns {@code "up [tool1,
 *       tool2]"} or {@code "down"}. Keys are prefixed with {@code "mcp_"} (e.g. {@code
 *       "mcp_mcpsample"}).
 *   <li><strong>Plugin MCP servers</strong> — same live probe as external MCP servers, for
 *       connected {@code plugins.entries[*]}. Keys are prefixed with {@code "plugin_"}.
 * </ul>
 *
 * <p>All probes run in parallel and are bounded by {@link #PROBE_TIMEOUT}.
 */
@RestController
public class DashboardStatusController {

  private static final Logger log = LoggerFactory.getLogger(DashboardStatusController.class);

  private static final Duration PROBE_TIMEOUT = Duration.ofSeconds(2);

  /** When this router's JVM started; the dashboard shows it as "Up since". */
  private final Instant startedAt =
      Instant.ofEpochMilli(ManagementFactory.getRuntimeMXBean().getStartTime());

  private final HttpClient http;
  private final DashboardProperties dashboard;
  private final ExternalMcpRegistry mcpRegistry;
  private final PluginRegistry pluginRegistry;

  /**
   * Creates a {@code DashboardStatusController} with the given MCP and plugin registries.
   *
   * @param dashboard the configured service cards and probe URLs
   * @param mcpRegistry the registry used to enumerate and probe connected external MCP servers
   * @param pluginRegistry the registry used to enumerate and probe connected plugin MCP servers
   */
  public DashboardStatusController(
      final DashboardProperties dashboard,
      final ExternalMcpRegistry mcpRegistry,
      final PluginRegistry pluginRegistry) {
    this.dashboard = dashboard;
    this.mcpRegistry = mcpRegistry;
    this.pluginRegistry = pluginRegistry;
    this.http = HttpClient.newBuilder().connectTimeout(PROBE_TIMEOUT).build();
  }

  /**
   * Probes all cluster nodes and connected MCP servers and returns their health status.
   *
   * @return map of node/server name → status string (e.g. {@code "ok"} or an error message)
   */
  @GetMapping(value = "/api/status", produces = MediaType.APPLICATION_JSON_VALUE)
  public Map<String, String> status() {
    final Map<String, CompletableFuture<String>> futures = new LinkedHashMap<>();

    // ── HTTP probes (cluster nodes) ───────────────────────────────────────
    for (final DashboardProperties.Service service : dashboard.getServices()) {
      final String url = service.getProbe();
      futures.put(service.getKey(), CompletableFuture.supplyAsync(() -> probe(url)));
    }

    // ── MCP live probes ───────────────────────────────────────────────────
    // Each probe calls listTools() on the live server (stdio subprocess or HTTP).
    // Fast on a healthy server (single JSON-RPC round-trip); throws quickly
    // if the subprocess has died (broken-pipe/EOF).  Bounded by PROBE_TIMEOUT.
    for (final McpClientSupport client : mcpRegistry.clients()) {
      futures.put(
          "mcp_" + client.name(),
          CompletableFuture.supplyAsync(client::liveStatus)
              .orTimeout(PROBE_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)
              .exceptionally(e -> "down"));
    }

    // ── Plugin MCP live probes ─────────────────────────────────────────────
    // Same live listTools() round-trip as external MCP servers, for connected plugins.
    for (final McpClientSupport client : pluginRegistry.clients()) {
      futures.put(
          "plugin_" + client.name(),
          CompletableFuture.supplyAsync(client::liveStatus)
              .orTimeout(PROBE_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)
              .exceptionally(e -> "down"));
    }

    final Map<String, String> result = new LinkedHashMap<>();
    for (final Map.Entry<String, CompletableFuture<String>> entry : futures.entrySet()) {
      result.put(entry.getKey(), entry.getValue().join());
    }
    result.put("router_started", startedAt.toString());
    return result;
  }

  /**
   * The commit and build of each service we build (the cards with an {@code info} URL), read from
   * its {@code /actuator/info}: the {@code build-info.properties} and {@code git.properties} that
   * build-logic's {@code appInfo} task packs into every boot jar. A service that doesn't answer, or
   * answers without them, is left out.
   *
   * @return card key → {@code commit} (abbreviated), {@code dirty}, {@code commitTime}, {@code
   *     built}, {@code version}; values that are missing are left out
   */
  @GetMapping(value = "/api/versions", produces = MediaType.APPLICATION_JSON_VALUE)
  public Map<String, Map<String, String>> versions() {
    final Map<String, CompletableFuture<Map<String, String>>> futures = new LinkedHashMap<>();
    for (final DashboardProperties.Service service : dashboard.getServices()) {
      final String url = service.getInfo();
      if (url != null && !url.isBlank()) {
        futures.put(service.getKey(), CompletableFuture.supplyAsync(() -> version(url)));
      }
    }
    final Map<String, Map<String, String>> result = new LinkedHashMap<>();
    futures.forEach(
        (key, f) -> {
          final Map<String, String> v = f.join();
          if (!v.isEmpty()) {
            result.put(key, v);
          }
        });
    return result;
  }

  /** One service's version from its {@code /actuator/info}, or an empty map. */
  Map<String, String> version(final String url) {
    final Map<String, String> v = new LinkedHashMap<>();
    try {
      final HttpResponse<String> res =
          http.send(
              HttpRequest.newBuilder(URI.create(url)).timeout(PROBE_TIMEOUT).GET().build(),
              HttpResponse.BodyHandlers.ofString());
      if (res.statusCode() == 200) {
        final JsonNode info = JSON.readTree(res.body());
        final JsonNode git = info.path("git");
        final JsonNode id = git.path("commit").path("id");
        put(v, "commit", id.isTextual() ? id.asText() : id.path("abbrev").asText(null));
        put(v, "dirty", git.path("dirty").asText(null));
        put(v, "commitTime", git.path("commit").path("time").asText(null));
        put(v, "built", info.path("build").path("time").asText(null));
        put(v, "version", info.path("build").path("version").asText(null));
      }
    } catch (final IOException e) {
      log.debug("Version of {} unavailable: {}", url, e.getMessage());
    } catch (final InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    return v;
  }

  private static void put(final Map<String, String> map, final String key, final String value) {
    if (value != null && !value.isBlank()) {
      map.put(key, value);
    }
  }

  private static final ObjectMapper JSON = new ObjectMapper();

  /**
   * The dashboard's service cards, in display order (from {@code dashboard.properties}).
   *
   * @return one entry per card: key, name, desc, link and the optional dashboard link, gate, HTTPS
   *     address and section
   */
  @GetMapping(value = "/api/services", produces = MediaType.APPLICATION_JSON_VALUE)
  public List<Map<String, String>> services() {
    return dashboard.getServices().stream()
        .map(
            s -> {
              final Map<String, String> card = new LinkedHashMap<>();
              card.put("key", s.getKey());
              card.put("name", s.getName());
              card.put("desc", s.getDesc());
              card.put("url", s.getLink());
              if (s.getDashboard() != null && !s.getDashboard().isBlank()) {
                card.put("dashboard", s.getDashboard());
              }
              if (s.getGate() != null && !s.getGate().isBlank()) {
                card.put("gate", s.getGate());
              }
              if (s.getPublicUrl() != null && !s.getPublicUrl().isBlank()) {
                card.put("publicUrl", s.getPublicUrl());
              }
              if (s.getSection() != null && !s.getSection().isBlank()) {
                card.put("section", s.getSection());
              }
              return card;
            })
        .toList();
  }

  /**
   * Proxies the ingest watcher's feed last-run status to avoid CORS issues on the dashboard.
   *
   * @return raw JSON from the ingest watcher, or an empty object if unreachable
   */
  @GetMapping(value = "/api/ingest/status", produces = MediaType.APPLICATION_JSON_VALUE)
  public String ingestStatus() {
    try {
      final HttpRequest request =
          HttpRequest.newBuilder()
              .uri(URI.create(dashboard.getIngestStatusUrl()))
              .timeout(PROBE_TIMEOUT)
              .GET()
              .build();
      final HttpResponse<String> response =
          http.send(request, HttpResponse.BodyHandlers.ofString());
      return response.body();
    } catch (Exception e) {
      return "{}";
    }
  }

  private String probe(final String url) {
    String status;
    try {
      final HttpRequest request =
          HttpRequest.newBuilder().uri(URI.create(url)).timeout(PROBE_TIMEOUT).GET().build();
      final HttpResponse<Void> response =
          http.send(request, HttpResponse.BodyHandlers.discarding());
      status = response.statusCode() < 500 ? "up" : "down";
    } catch (Exception e) {
      log.warn(
          "DashboardStatusController: probe failed for {} — {}: {}",
          url,
          e.getClass().getSimpleName(),
          e.getMessage());
      status = "down";
    }
    return status;
  }
}
