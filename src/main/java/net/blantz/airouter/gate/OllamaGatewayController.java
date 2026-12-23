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
package net.blantz.airouter.gate;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Optional;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;

/**
 * The pass-through: an Ollama-compatible endpoint per node, {@code /ollama/<node>/api/*}, that
 * forwards the request to that node's Ollama inside its gate and streams the answer back unchanged
 * (each chunk flushed as it arrives). git-agent and anything else that should wait its turn uses it
 * as its Ollama base URL ({@code cluster.ollama.<id>.gateway-url}).
 *
 * <p>The gate's model is the body's {@code model}; the priority is the {@value Priority#HEADER}
 * header ({@code background} for git-agent), {@code interactive} when absent. {@code /api/tags},
 * {@code /api/ps}, {@code /api/show} and {@code /api/version} skip the gate: they're instant and
 * health checks use them. A request that waits past the node's {@code max-wait} gets HTTP 503 with
 * the node, the model and the line's length.
 *
 * <p>Only the endpoints in {@link #ALLOWED} are forwarded, never one that changes a node's models,
 * and a browser page from another origin is refused (Ai-router#11).
 *
 * <p>A client that goes away while its request waits keeps its place until it is admitted; the
 * first failed write then closes the call to Ollama (which stops generating) and frees the slot.
 */
@RestController
public class OllamaGatewayController {

  private static final Logger log = LoggerFactory.getLogger(OllamaGatewayController.class);

  /** Endpoints that skip the gate. */
  static final Set<String> UNGATED = Set.of("tags", "ps", "show", "version");

  /**
   * The only endpoints forwarded (Ai-router#11): what clients need to run models and read their
   * state. {@code pull}, {@code create}, {@code delete}, {@code copy}, {@code push} and {@code
   * blobs} change a node's models and are refused.
   */
  static final Set<String> ALLOWED =
      Set.of("chat", "generate", "embed", "embeddings", "tags", "ps", "show", "version");

  /** The largest request body forwarded: a chat with a few images fits; more is refused. */
  static final int MAX_BODY = 64 * 1024 * 1024;

  /** How long Ollama may take to send its response headers (a long unstreamed generation). */
  static final Duration RESPONSE_TIMEOUT = Duration.ofMinutes(30);

  private static final String PREFIX = "/ollama/";
  private static final String ERROR = "error";

  private final GateProperties properties;
  private final NodeGates gates;
  private final HttpClient http;
  private final ObjectMapper mapper = new ObjectMapper();
  private Set<String> allowedOrigins = Set.of();

  /**
   * Creates the controller.
   *
   * @param properties the nodes' URLs
   * @param gates the gates
   */
  @Autowired
  public OllamaGatewayController(final GateProperties properties, final NodeGates gates) {
    this(
        properties,
        gates,
        HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .version(HttpClient.Version.HTTP_1_1)
            .build());
  }

  OllamaGatewayController(
      final GateProperties properties, final NodeGates gates, final HttpClient http) {
    this.properties = properties;
    this.gates = gates;
    this.http = http;
  }

  /**
   * The browser origins allowed to call the pass-through: the router's own pages and any listed. A
   * request with no {@code Origin} (git-agent, scripts, Ollama clients) is always allowed; one from
   * any other page is refused, since Ollama itself never sees the origin (Ai-router#11).
   *
   * @param routerUrl the router's own URL ({@code cluster.router.url})
   * @param extra more allowed origins ({@code cluster.gate.allowed-origins}), comma-separated
   */
  @Autowired(required = false)
  public void setAllowedOrigins(
      @org.springframework.beans.factory.annotation.Value("${cluster.router.url:}")
          final String routerUrl,
      @org.springframework.beans.factory.annotation.Value("${cluster.gate.allowed-origins:}")
          final String extra) {
    final java.util.Set<String> origins = new java.util.HashSet<>();
    for (final String origin : (routerUrl + "," + extra).split(",")) {
      if (!origin.isBlank()) origins.add(origin(origin));
    }
    this.allowedOrigins = Set.copyOf(origins);
  }

  // scheme://host[:port], lower case, without a path or trailing slash.
  private static String origin(final String url) {
    final URI uri = URI.create(url.strip());
    final String port = uri.getPort() < 0 ? "" : ":" + uri.getPort();
    return (uri.getScheme() + "://" + uri.getHost() + port).toLowerCase(java.util.Locale.ROOT);
  }

  /**
   * Forwards one Ollama API call to a node.
   *
   * @param node the node id
   * @param request the client's request
   * @param response the client's response
   * @throws IOException when writing to the client fails
   */
  @RequestMapping(
      value = "/ollama/{node}/api/**",
      method = {RequestMethod.GET, RequestMethod.POST, RequestMethod.HEAD})
  public void forward(
      @PathVariable final String node,
      final HttpServletRequest request,
      final HttpServletResponse response)
      throws IOException {
    final GateProperties.OllamaNode target = properties.getOllama().get(node);
    if (target == null || target.getUrl() == null || target.getUrl().isBlank()) {
      error(response, HttpServletResponse.SC_NOT_FOUND, "unknown node: " + node, null);
      return;
    }
    final String path = request.getRequestURI().substring(PREFIX.length() + node.length());
    if (!ALLOWED.contains(endpoint(path))) {
      error(response, HttpServletResponse.SC_FORBIDDEN, "not forwarded: " + path, null);
      return;
    }
    final String from = request.getHeader("Origin");
    if (from != null && !allowedOrigins.contains(safeOrigin(from))) {
      error(response, HttpServletResponse.SC_FORBIDDEN, "origin not allowed: " + from, null);
      return;
    }
    final String query = request.getQueryString() == null ? "" : "?" + request.getQueryString();
    final byte[] body = request.getInputStream().readNBytes(MAX_BODY + 1);
    if (body.length > MAX_BODY) {
      error(response, 413, "request body over " + MAX_BODY + " bytes", null);
      return;
    }
    final Priority priority = Priority.fromHeader(request.getHeader(Priority.HEADER));

    final Optional<NodeGate> gate = gates.gate(node);
    NodeGate.Permit permit = NodeGate.NONE;
    if (gate.isPresent() && !UNGATED.contains(endpoint(path))) {
      final String model = GatedHttpClient.model(new String(body, StandardCharsets.UTF_8));
      try {
        permit = gates.acquire(gate.get(), model, priority);
      } catch (NodeBusyException e) {
        error(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, e.getMessage(), e);
        return;
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        error(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, "interrupted", null);
        return;
      }
    }
    try (NodeGate.Permit ignored = permit) {
      relay(target.getUrl() + path + query, request, body, response);
    }
  }

  // An Origin header as an origin, or "" when it can't be read ("null" from a sandboxed page).
  private static String safeOrigin(final String header) {
    try {
      return origin(header);
    } catch (IllegalArgumentException e) {
      return "";
    }
  }

  /**
   * The endpoint after {@code /api/}: {@code chat} for {@code /api/chat}.
   *
   * @param path the path from {@code /api/}
   * @return its first segment after {@code /api/}
   */
  static String endpoint(final String path) {
    final String rest = path.startsWith("/api/") ? path.substring("/api/".length()) : path;
    final int slash = rest.indexOf('/');
    return slash < 0 ? rest : rest.substring(0, slash);
  }

  private void relay(
      final String url,
      final HttpServletRequest request,
      final byte[] body,
      final HttpServletResponse response)
      throws IOException {
    final HttpRequest.Builder builder =
        HttpRequest.newBuilder(URI.create(url))
            .timeout(RESPONSE_TIMEOUT)
            .method(
                request.getMethod(),
                body.length == 0
                    ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofByteArray(body));
    if (request.getContentType() != null) builder.header("Content-Type", request.getContentType());

    final HttpResponse<InputStream> upstream;
    try {
      upstream = http.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
    } catch (IOException e) {
      log.warn("Ollama pass-through: {} failed: {}", url, e.getMessage());
      error(response, HttpServletResponse.SC_BAD_GATEWAY, "Ollama call failed: " + e, null);
      return;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      error(response, HttpServletResponse.SC_SERVICE_UNAVAILABLE, "interrupted", null);
      return;
    }

    response.setStatus(upstream.statusCode());
    upstream.headers().firstValue("Content-Type").ifPresent(response::setContentType);
    // Closing the upstream body (try-with-resources) drops the connection, so Ollama stops when
    // the client goes away and a write fails.
    try (InputStream in = upstream.body()) {
      final OutputStream out = response.getOutputStream();
      final byte[] buffer = new byte[8192];
      int n;
      while ((n = in.read(buffer)) > 0) {
        out.write(buffer, 0, n);
        out.flush();
      }
    }
  }

  private void error(
      final HttpServletResponse response,
      final int status,
      final @Nullable String message,
      final @Nullable NodeBusyException busy)
      throws IOException {
    final ObjectNode json = mapper.createObjectNode().put(ERROR, message);
    if (busy != null) {
      json.put("node", busy.node()).put("model", busy.model()).put("waiting", busy.waiting());
    }
    response.setStatus(status);
    response.setContentType("application/json");
    response.getOutputStream().write(mapper.writeValueAsBytes(json));
  }
}
