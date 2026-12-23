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
package net.blantz.airouter.code;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code /api/code}: search the code index, see its state, and ask for a re-index (what the
 * post-commit hook calls).
 */
@RestController
@RequestMapping("/api/code")
@ConditionalOnBooleanProperty(name = "cluster.code-search.enabled", matchIfMissing = true)
public class CodeSearchController {

  private final CodeSearchService search;
  private final CodeIndexer indexer;
  private final CodeSearchProperties properties;
  private final CodeSearchAccess access;

  /**
   * Creates the controller.
   *
   * @param search the code search
   * @param indexer the indexer
   * @param properties the defaults
   * @param access who may search (this host and Spock's)
   */
  public CodeSearchController(
      final CodeSearchService search,
      final CodeIndexer indexer,
      final CodeSearchProperties properties,
      final CodeSearchAccess access) {
    this.search = search;
    this.indexer = indexer;
    this.properties = properties;
    this.access = access;
  }

  /**
   * Searches the code; 403 for a caller other than this host or Spock's (Ai-router#24).
   *
   * @param q what to look for
   * @param repo only this repo
   * @param tests whether test code may be returned
   * @param limit number of results
   * @param rerank {@code false} for the vector order (the retrieval eval)
   * @param request the HTTP request (its caller's address)
   * @return the hits, best first
   * @throws ExecutionException if Qdrant fails
   * @throws InterruptedException if interrupted
   */
  @GetMapping("/search")
  public ResponseEntity<List<CodeSearchService.CodeHit>> search(
      @RequestParam final String q,
      @RequestParam(required = false) final String repo,
      @RequestParam(defaultValue = "false") final boolean tests,
      @RequestParam(required = false) final Integer limit,
      @RequestParam(defaultValue = "true") final boolean rerank,
      final jakarta.servlet.http.HttpServletRequest request)
      throws ExecutionException, InterruptedException {
    if (!access.allowed(request.getRemoteAddr())) {
      return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
    }
    final int n = limit == null ? properties.getSearch().getMaxResults() : limit;
    return ResponseEntity.ok(
        search.search(
            q, repo, tests, Math.clamp(n, 1, 50), properties.getSearch().getMinScore(), rerank));
  }

  /**
   * Returns the indexer's state.
   *
   * @return the status
   */
  @GetMapping("/status")
  public CodeIndexer.Status status() {
    return indexer.status();
  }

  /**
   * Queues an index run (only changed files are re-embedded).
   *
   * @return 202 once queued
   */
  @PostMapping("/index")
  public ResponseEntity<Map<String, Object>> index() {
    indexer.requestRun();
    return ResponseEntity.status(HttpStatus.ACCEPTED).body(Map.of("queued", true));
  }
}
