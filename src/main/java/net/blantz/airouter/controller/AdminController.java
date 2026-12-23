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

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import net.blantz.airouter.registry.BackendRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/**
 * Administrative endpoints for the AI Router.
 *
 * <h2>Endpoints</h2>
 *
 * <ul>
 *   <li>{@code POST /api/admin/refresh} — triggers an immediate {@link BackendRegistry} refresh
 *       without waiting for the scheduled cycle. Use this after pulling a new model on any Ollama
 *       node so it becomes available to inbound clients immediately.
 *   <li>{@code GET /api/admin/health} — returns the current health status of all configured
 *       backends and a summary of discovered models.
 * </ul>
 */
@RestController
@RequestMapping("/api/admin")
public class AdminController {

  private static final Logger log = LoggerFactory.getLogger(AdminController.class);

  private final BackendRegistry backendRegistry;

  /**
   * Creates an {@code AdminController} backed by the given registry.
   *
   * @param backendRegistry the registry used for refresh and health queries
   */
  public AdminController(final BackendRegistry backendRegistry) {
    this.backendRegistry = backendRegistry;
  }

  /**
   * Triggers an immediate model-discovery refresh across all configured backends.
   *
   * <p>Returns a summary of the new health state after the refresh completes. The refresh is
   * synchronous — the response is returned only after all backends have been queried (or timed
   * out).
   *
   * <p>Usage after pulling a new model on a cluster node:
   *
   * <pre>
   *   curl -X POST http://&lt;router-host&gt;:8080/api/admin/refresh
   * </pre>
   *
   * @return a JSON summary with {@code refreshed}, {@code timestamp}, {@code durationMs}, {@code
   *     health}, and {@code modelCount} fields
   */
  @PostMapping("/refresh")
  public ResponseEntity<Map<String, Object>> refresh() {
    log.info("AdminController: manual registry refresh triggered");
    final long start = System.currentTimeMillis();

    backendRegistry.refresh();

    final Map<String, Object> response = new LinkedHashMap<>();
    response.put("refreshed", true);
    response.put("timestamp", Instant.now().toString());
    response.put("durationMs", System.currentTimeMillis() - start);
    response.put("health", backendRegistry.healthSnapshot());
    response.put("modelCount", backendRegistry.allModels().size());

    return ResponseEntity.ok(response);
  }

  /**
   * Returns the current health state of all configured backends and the total count of discovered
   * models.
   *
   * <p>Usage:
   *
   * <pre>
   *   curl http://&lt;router-host&gt;:8080/api/admin/health
   * </pre>
   *
   * @return a JSON summary with {@code timestamp}, {@code health}, {@code backends} (each one's
   *     health, the models its node had loaded at the last probe and its last failure;
   *     Ai-router#17) and {@code modelCount} fields
   */
  @GetMapping("/health")
  public ResponseEntity<Map<String, Object>> health() {
    final Map<String, Object> response = new LinkedHashMap<>();
    response.put("timestamp", Instant.now().toString());
    response.put("health", backendRegistry.healthSnapshot());
    response.put("backends", backendRegistry.healthDetails());
    response.put("modelCount", backendRegistry.allModels().size());
    return ResponseEntity.ok(response);
  }
}
