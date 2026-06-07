package com.lantz.airouter.controller;

import com.lantz.mcpclient.ExternalMcpRegistry;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * Probes all cluster service endpoints in parallel and returns a JSON map of
 * service key → status string. Called by the dashboard page every 30 seconds.
 *
 * <p>The browser cannot directly ping cross-origin endpoints, so the router acts
 * as a health-check proxy to avoid CORS issues on the dashboard.</p>
 *
 * <h2>Entry types</h2>
 * <ul>
 *   <li><strong>Cluster nodes</strong> (Ollama, Qdrant, actuator) — HTTP GET probe;
 *       returns {@code "up"} or {@code "down"}.</li>
 *   <li><strong>External MCP servers</strong> — live {@code listTools()} JSON-RPC round-trip
 *       via {@link com.lantz.mcpclient.McpClientSupport#liveStatus()}; returns
 *       {@code "up [tool1, tool2]"} or {@code "down"}.
 *       Keys are prefixed with {@code "mcp_"} (e.g. {@code "mcp_mcpsample"}).</li>
 * </ul>
 *
 * <p>All probes run in parallel and are bounded by {@link #PROBE_TIMEOUT}.</p>
 */
@RestController
public class DashboardStatusController {

    private static final Duration PROBE_TIMEOUT = Duration.ofSeconds(2);

    private static final Map<String, String> ENDPOINTS = Map.of(
            "qdrant",     "http://10.0.0.254:6333/healthz",
            "actuator",   "http://10.0.1.251:8080/actuator/health",
            "ollama_m4",  "http://10.0.1.251:11434/api/tags",
            "ollama_pro", "http://10.0.1.250:11434/api/tags",
            "ollama_mini","http://10.0.1.248:11434/api/tags",
            "mini1",      "http://10.0.1.252:11434/api/tags",
            "mini2",      "http://10.0.1.253:11434/api/tags"
    );

    private final HttpClient         http;
    private final ExternalMcpRegistry mcpRegistry;

    /**
     * Creates a {@code DashboardStatusController} with the given MCP registry.
     *
     * @param mcpRegistry the registry used to enumerate and probe connected MCP servers
     */
    public DashboardStatusController(ExternalMcpRegistry mcpRegistry) {
        this.mcpRegistry = mcpRegistry;
        this.http = HttpClient.newBuilder()
                .connectTimeout(PROBE_TIMEOUT)
                .build();
    }

    /**
     * Probes all cluster nodes and connected MCP servers and returns their health status.
     *
     * @return map of node/server name → status string (e.g. {@code "ok"} or an error message)
     */
    @GetMapping(value = "/api/status", produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, String> status() {
        Map<String, CompletableFuture<String>> futures = new LinkedHashMap<>();

        // ── HTTP probes (cluster nodes) ───────────────────────────────────────
        for (Map.Entry<String, String> entry : ENDPOINTS.entrySet()) {
            String key = entry.getKey();
            String url = entry.getValue();
            futures.put(key, CompletableFuture.supplyAsync(() -> probe(url)));
        }

        // ── MCP live probes ───────────────────────────────────────────────────
        // Each probe calls listTools() on the live server (stdio subprocess or HTTP).
        // Fast on a healthy server (single JSON-RPC round-trip); throws quickly
        // if the subprocess has died (broken-pipe/EOF).  Bounded by PROBE_TIMEOUT.
        for (var client : mcpRegistry.clients()) {
            futures.put("mcp_" + client.name(),
                    CompletableFuture.supplyAsync(client::liveStatus)
                            .orTimeout(PROBE_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)
                            .exceptionally(e -> "down"));
        }

        Map<String, String> result = new LinkedHashMap<>();
        for (Map.Entry<String, CompletableFuture<String>> entry : futures.entrySet()) {
            result.put(entry.getKey(), entry.getValue().join());
        }
        return result;
    }

    private String probe(String url) {
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(PROBE_TIMEOUT)
                    .GET()
                    .build();
            HttpResponse<Void> response = http.send(request, HttpResponse.BodyHandlers.discarding());
            return response.statusCode() < 500 ? "up" : "down";
        } catch (Exception e) {
            return "down";
        }
    }
}
