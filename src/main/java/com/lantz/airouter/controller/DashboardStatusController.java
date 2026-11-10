package com.lantz.airouter.controller;

import com.lantz.airouter.config.DashboardProperties;
import com.lantz.airouter.plugins.PluginRegistry;
import com.lantz.mcpclient.ExternalMcpRegistry;
import com.lantz.mcpclient.McpClientSupport;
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
 *       {@link com.lantz.mcpclient.McpClientSupport#liveStatus()}; returns {@code "up [tool1,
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
   * The dashboard's service cards, in display order (from {@code dashboard.properties}).
   *
   * @return one entry per card: key, name, desc, link and the optional dashboard link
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
