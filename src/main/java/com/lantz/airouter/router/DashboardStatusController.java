package com.lantz.airouter.router;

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

/**
 * Probes all cluster service endpoints in parallel and returns a JSON map of
 * service key → "up" | "down". Called by the dashboard page every 30 seconds.
 *
 * The browser cannot directly ping cross-origin endpoints, so the router acts
 * as a health-check proxy to avoid CORS issues on the dashboard.
 */
@RestController
public class DashboardStatusController {

    private static final Duration PROBE_TIMEOUT = Duration.ofSeconds(2);

    private static final Map<String, String> ENDPOINTS = Map.of(
            "exo",       "http://10.0.1.251:52415",
            "qdrant",    "http://10.0.0.254:6333/healthz",
            "actuator",  "http://10.0.1.251:8080/actuator/health",
            "ollama_m4", "http://10.0.1.251:11434/api/tags",
            "ollama_pro","http://10.0.1.250:11434/api/tags",
            "ollama_mini","http://10.0.1.248:11434/api/tags",
            "mini1",     "http://10.0.1.252:11434/api/tags",
            "mini2",     "http://10.0.1.253:11434/api/tags"
    );

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(PROBE_TIMEOUT)
            .build();

    @GetMapping(value = "/api/status", produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, String> status() {
        Map<String, CompletableFuture<String>> futures = new LinkedHashMap<>();

        for (Map.Entry<String, String> entry : ENDPOINTS.entrySet()) {
            String key = entry.getKey();
            String url = entry.getValue();
            futures.put(key, CompletableFuture.supplyAsync(() -> probe(url)));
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
