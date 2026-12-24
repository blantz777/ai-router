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
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.micrometer.core.instrument.Metrics;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import net.blantz.airouter.feedback.RequestTrace;
import net.blantz.airouter.registry.BackendEntry;
import net.blantz.airouter.registry.BackendRegistry;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code POST /v1/feedback} (spock#12): a thumbs up or down, and an optional note, on one answer,
 * logged with what that request did ({@link RequestTrace}: route, models and their nodes, retrieved
 * chunks, tool). Under {@code /v1} so Spock's CORS origin reaches it. One JSON line per vote in
 * {@code cluster.feedback.log-file}, and {@code airouter_feedback_total{rating, route}} in {@code
 * /actuator/prometheus}. A later vote on the same answer is another line; the newest wins when
 * read.
 */
@RestController
public class FeedbackController {

  private static final Logger log = LoggerFactory.getLogger(FeedbackController.class);

  private static final Pattern ID = Pattern.compile("[A-Za-z0-9._:-]{1,100}");

  /** Longest note kept. */
  static final int MAX_NOTE = 2000;

  private final BackendRegistry registry;
  private final Path logFile;
  private final ObjectMapper mapper = new ObjectMapper();

  private final long maxBytes;
  private final Object writing = new Object();

  /**
   * Creates the controller with the default size limit.
   *
   * @param registry the backends (a model's node)
   * @param logFile where votes go
   */
  public FeedbackController(final BackendRegistry registry, final String logFile) {
    this(registry, logFile, 10L * 1024 * 1024);
  }

  /**
   * Creates the controller.
   *
   * @param registry the backends (a model's node)
   * @param logFile where votes go ({@code cluster.feedback.log-file})
   * @param maxBytes the size at which the file is set aside as {@code <name>.1}, replacing the one
   *     set aside before, and a new file started ({@code cluster.feedback.max-bytes}, default 10
   *     MB), so votes never take more than about twice this on disk (Ai-router#43). Zero or less:
   *     never
   */
  @org.springframework.beans.factory.annotation.Autowired
  public FeedbackController(
      final BackendRegistry registry,
      @Value("${cluster.feedback.log-file:${user.home}/ai-env/router/feedback.jsonl}")
          final String logFile,
      @Value("${cluster.feedback.max-bytes:10485760}") final long maxBytes) {
    this.registry = registry;
    this.logFile = Path.of(logFile);
    this.maxBytes = maxBytes;
  }

  /**
   * Logs a vote.
   *
   * @param body {@code {"request_id", "rating": "up"|"down", "note"?}}
   * @return 202 {@code {"logged": true, "traced": …}}, or 400 for a bad body
   */
  @PostMapping("/v1/feedback")
  public ResponseEntity<Map<String, Object>> feedback(@RequestBody final JsonNode body) {
    final String id = body.path("request_id").asText("");
    final String rating = body.path("rating").asText("");
    if (!ID.matcher(id).matches() || !("up".equals(rating) || "down".equals(rating))) {
      return ResponseEntity.badRequest()
          .body(Map.of("error", "request_id and rating (up or down) are required"));
    }
    String note = body.path("note").asText("").strip();
    if (note.length() > MAX_NOTE) note = note.substring(0, MAX_NOTE);
    final Optional<RequestTrace.Trace> trace = RequestTrace.find(id);
    final ObjectNode line =
        mapper
            .createObjectNode()
            .put("time", Instant.now().toString())
            .put("request_id", id)
            .put("rating", rating)
            .put("note", note);
    trace.ifPresent(t -> describe(line, t));
    try {
      final String text = mapper.writeValueAsString(line) + "\n";
      synchronized (writing) {
        Files.createDirectories(logFile.toAbsolutePath().getParent());
        if (maxBytes > 0 && Files.exists(logFile) && Files.size(logFile) >= maxBytes) {
          Files.move(
              logFile,
              logFile.resolveSibling(logFile.getFileName() + ".1"),
              StandardCopyOption.REPLACE_EXISTING);
        }
        Files.writeString(
            logFile,
            text,
            StandardCharsets.UTF_8,
            StandardOpenOption.CREATE,
            StandardOpenOption.APPEND);
      }
    } catch (IOException e) {
      log.warn("Feedback: can't write {} -- {}", logFile, e.toString());
      return ResponseEntity.internalServerError().body(Map.of("error", "not logged"));
    }
    final String route = trace.map(RequestTrace.Trace::route).orElse(null);
    Metrics.counter(
            "airouter.feedback", "rating", rating, "route", route == null ? "unknown" : route)
        .increment();
    log.info("Feedback: {} on {} (route {})", rating, id, route);
    return ResponseEntity.accepted().body(Map.of("logged", true, "traced", trace.isPresent()));
  }

  private void describe(final ObjectNode line, final RequestTrace.Trace t) {
    line.put("session", t.session())
        .put("protocol", t.protocol())
        .put("requested_model", t.requestedModel())
        .put("route", t.route())
        .put("retrieved_chunks", t.retrievedChunks())
        .put("tool", t.tool())
        .put("started_at", t.startedAt().toString())
        .put("millis", t.millis());
    final ArrayNode models = line.putArray("models");
    for (final String m : t.models()) {
      models.addObject().put("model", m).put("node", node(m));
    }
  }

  /** The node serving a model (its backend's URL), or {@code null} when none is known. */
  private @Nullable String node(final String model) {
    for (final BackendEntry b : registry.allBackends()) {
      if (model.equals(b.defaultModel()) || b.models().contains(model)) return b.url();
    }
    return null;
  }
}
