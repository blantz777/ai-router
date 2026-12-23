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
package net.blantz.airouter.memory;

import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import net.blantz.airouter.code.CodeSearchAccess;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * The durable memory's page and API (Ai-router#15): {@code GET /api/memory/facts}, {@code POST}
 * ({@code {"text": …}}) and {@code DELETE /api/memory/facts/{id}}; the page is {@code /memory}
 * ({@code static/memory.html}). Personal notes, so only the router's own host and Spock's host get
 * them ({@link CodeSearchAccess}'s rule); anyone else gets 403.
 */
@RestController
public class DurableMemoryController {

  private final ObjectProvider<DurableMemory> memory;
  private final CodeSearchAccess access;

  /**
   * Creates the controller.
   *
   * @param memory the store, when durable memory is on
   * @param access who may read and change it
   */
  public DurableMemoryController(
      final ObjectProvider<DurableMemory> memory, final CodeSearchAccess access) {
    this.memory = memory;
    this.access = access;
  }

  private @Nullable ResponseEntity<Object> guard(final HttpServletRequest request) {
    if (!access.allowed(request.getRemoteAddr())) {
      return ResponseEntity.status(HttpStatus.FORBIDDEN)
          .body(Map.of("error", "durable memory answers this host and Spock's only"));
    }
    if (memory.getIfAvailable() == null) {
      return ResponseEntity.status(HttpStatus.NOT_FOUND)
          .body(Map.of("error", "durable memory is off (memory.durable.enabled=false)"));
    }
    return null;
  }

  /**
   * The page.
   *
   * @return a redirect to {@code /memory.html}
   */
  @GetMapping("/memory")
  public ResponseEntity<Void> page() {
    return ResponseEntity.status(HttpStatus.FOUND).header("Location", "/memory.html").build();
  }

  /**
   * Every fact, oldest first.
   *
   * @param request the HTTP request (its address is checked)
   * @return the facts
   */
  @GetMapping("/api/memory/facts")
  public ResponseEntity<Object> list(final HttpServletRequest request) {
    final ResponseEntity<Object> refused = guard(request);
    if (refused != null) return refused;
    final List<DurableMemory.Fact> facts = memory.getObject().all();
    return ResponseEntity.ok(facts);
  }

  /**
   * Stores a fact.
   *
   * @param body {@code {"text": …}}
   * @param request the HTTP request
   * @return the stored fact, or 400 for a blank one
   */
  @PostMapping("/api/memory/facts")
  public ResponseEntity<Object> add(
      @RequestBody final Map<String, String> body, final HttpServletRequest request) {
    final ResponseEntity<Object> refused = guard(request);
    if (refused != null) return refused;
    try {
      return ResponseEntity.ok(memory.getObject().add(body.get("text")));
    } catch (IllegalArgumentException e) {
      return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
    }
  }

  /**
   * Deletes a fact.
   *
   * @param id its id
   * @param request the HTTP request
   * @return 204, or 404 when there is none
   */
  @DeleteMapping("/api/memory/facts/{id}")
  public ResponseEntity<Object> delete(
      @PathVariable("id") final String id, final HttpServletRequest request) {
    final ResponseEntity<Object> refused = guard(request);
    if (refused != null) return refused;
    return memory.getObject().delete(id)
        ? ResponseEntity.noContent().build()
        : ResponseEntity.notFound().build();
  }
}
