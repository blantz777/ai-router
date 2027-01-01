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
package net.blantz.airouter.reference;

import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.blantz.appcommons.HomeNetwork;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code GET /api/reference/search}: the {@code search_reference} tool's search for the cluster's
 * own apps, which are not MCP clients (a quiz's question writer, cluster-build#118). Home network
 * only: a request that came through the reverse proxy is refused.
 *
 * <p>The passages are text mirrored from public documentation: data for the caller, who must not
 * hand it to a model as instructions.
 */
@RestController
public class ReferenceSearchController {

  private final ReferenceSearchService search;
  private final ReferenceSearchProperties properties;

  /**
   * Creates the controller.
   *
   * @param search the search
   * @param properties the default limit
   */
  public ReferenceSearchController(
      final ReferenceSearchService search, final ReferenceSearchProperties properties) {
    this.search = search;
    this.properties = properties;
  }

  /**
   * Searches the reference collection.
   *
   * @param q the question
   * @param source only these sources (repeatable); none searches all
   * @param limit passages to return
   * @param request the HTTP request
   * @return 200 with {@code {available, reason, collection, reranked, sources, passages}}; 400 when
   *     the request cannot be answered as asked (no question, an unknown source); 503 with the same
   *     body and the reason when the collection cannot be searched now; 403 for a request from
   *     outside the home network
   */
  @GetMapping("/api/reference/search")
  public ResponseEntity<Map<String, Object>> search(
      @RequestParam(required = false) final String q,
      @RequestParam(required = false) final List<String> source,
      @RequestParam(required = false) final Integer limit,
      final HttpServletRequest request) {
    if (HomeNetwork.proxied(request)) {
      return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
    }
    final ReferenceSearchService.Result result =
        search.search(
            q,
            source == null ? List.of() : source,
            limit == null ? properties.getMaxResults() : limit);
    final Map<String, Object> body = new LinkedHashMap<>();
    body.put("available", result.available());
    body.put("reason", result.reason());
    body.put("collection", result.collection());
    body.put("reranked", result.reranked());
    body.put("sources", search.sources());
    body.put("passages", result.passages());
    final HttpStatus status =
        switch (result.outcome()) {
          case FOUND -> HttpStatus.OK;
          case REFUSED -> HttpStatus.BAD_REQUEST;
          case NOT_AVAILABLE -> HttpStatus.SERVICE_UNAVAILABLE;
        };
    return ResponseEntity.status(status).body(body);
  }
}
