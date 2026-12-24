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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import net.blantz.airouter.feedback.RequestTrace;
import net.blantz.airouter.registry.BackendEntry;
import net.blantz.airouter.registry.BackendRegistry;
import net.blantz.airouter.registry.BackendType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@DisplayName("FeedbackController")
class FeedbackControllerTest {

  private static final ObjectMapper M = new ObjectMapper();

  @TempDir Path dir;
  private final BackendRegistry registry = mock(BackendRegistry.class);

  @BeforeEach
  void setUp() {
    RequestTrace.clear();
    when(registry.allBackends())
        .thenReturn(
            List.of(
                new BackendEntry(
                    "f",
                    "http://fast:11434",
                    BackendType.OLLAMA,
                    "fast",
                    "",
                    "l",
                    "qwen",
                    "60s",
                    16384,
                    0,
                    List.of()),
                new BackendEntry(
                    "b",
                    "http://big:11434",
                    BackendType.OLLAMA,
                    "brainiac",
                    "",
                    "l",
                    "gpt-oss",
                    "60s",
                    32768,
                    0,
                    List.of("other"))));
  }

  private FeedbackController controller(final Path log) {
    return new FeedbackController(registry, log.toString());
  }

  @Test
  @DisplayName("logs a vote with the request's trace and its models' nodes")
  void logsWithTrace() throws Exception {
    RequestTrace.during(
        "req-1",
        "s",
        "OPENAI",
        "auto",
        () -> {
          RequestTrace.route("rag");
          RequestTrace.model("qwen");
          RequestTrace.model("other");
          RequestTrace.model("unknown");
          RequestTrace.retrieved(4);
        });
    final Path log = dir.resolve("sub/feedback.jsonl");
    final var r =
        controller(log)
            .feedback(
                M.readTree("{\"request_id\":\"req-1\",\"rating\":\"down\",\"note\":\" wrong \"}"));
    assertEquals(202, r.getStatusCode().value());
    assertEquals(true, r.getBody().get("traced"));
    final JsonNode line = M.readTree(Files.readString(log).strip());
    assertEquals("down", line.path("rating").asText());
    assertEquals("wrong", line.path("note").asText());
    assertEquals("rag", line.path("route").asText());
    assertEquals(4, line.path("retrieved_chunks").asInt());
    assertEquals("http://fast:11434", line.path("models").get(0).path("node").asText());
    assertEquals("http://big:11434", line.path("models").get(1).path("node").asText());
    assertTrue(line.path("models").get(2).path("node").isNull());
  }

  @Test
  @DisplayName("a vote counts per rating and the traced request's route")
  void aVoteIsCountedByItsRatingAndTheRequestsRoute() throws Exception {
    final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    Metrics.addRegistry(meters);
    try {
      RequestTrace.during("vote-1", "s", "OPENAI", "auto", () -> RequestTrace.route("rag"));
      controller(dir.resolve("f.jsonl"))
          .feedback(M.readTree("{\"request_id\":\"vote-1\",\"rating\":\"up\"}"));
      assertEquals(
          1.0,
          meters
              .find("airouter.feedback")
              .tag("rating", "up")
              .tag("route", "rag")
              .counter()
              .count());
    } finally {
      Metrics.removeRegistry(meters);
    }
  }

  @Test
  @DisplayName("an untraced id is still logged; a bad body is 400; an unwritable log is 500")
  void edges() throws Exception {
    final Path log = dir.resolve("f.jsonl");
    final var r =
        controller(log)
            .feedback(
                M.readTree(
                    "{\"request_id\":\"x\",\"rating\":\"up\",\"note\":\""
                        + "n".repeat(3000)
                        + "\"}"));
    assertEquals(false, r.getBody().get("traced"));
    assertEquals(
        FeedbackController.MAX_NOTE,
        M.readTree(Files.readString(log).strip()).path("note").asText().length());
    assertEquals(
        400, controller(log).feedback(M.readTree("{\"rating\":\"up\"}")).getStatusCode().value());
    assertEquals(
        400,
        controller(log)
            .feedback(M.readTree("{\"request_id\":\"x\",\"rating\":\"meh\"}"))
            .getStatusCode()
            .value());
    final Path blocked = Files.writeString(dir.resolve("file"), "x");
    assertEquals(
        500,
        controller(blocked.resolve("f.jsonl"))
            .feedback(M.readTree("{\"request_id\":\"x\",\"rating\":\"up\"}"))
            .getStatusCode()
            .value());
  }

  @Test
  @DisplayName("a full file is set aside as .1, replacing the last one, and a new file started")
  void rotatesAtTheLimit(@TempDir final Path dir) throws Exception {
    final Path log = dir.resolve("feedback.jsonl");
    final Path aside = dir.resolve("feedback.jsonl.1");
    final FeedbackController capped = new FeedbackController(registry, log.toString(), 20);
    final ObjectMapper mapper = new ObjectMapper();
    final JsonNode vote = mapper.readTree("{\"request_id\":\"r1\",\"rating\":\"up\"}");

    Files.writeString(log, "x".repeat(19));
    capped.feedback(vote);
    assertFalse(Files.exists(aside), "one byte under the limit: nothing set aside");
    final String first = Files.readString(log);
    assertTrue(first.startsWith("x".repeat(19) + "{"));

    Files.writeString(aside, "older");
    capped.feedback(vote);
    assertEquals(first, Files.readString(aside));
    assertEquals(1, Files.readAllLines(log).size());

    Files.writeString(log, "y".repeat(20));
    capped.feedback(vote);
    assertEquals("y".repeat(20), Files.readString(aside), "exactly at the limit");

    final Path free = dir.resolve("free.jsonl");
    Files.writeString(free, "z".repeat(50) + "\n");
    new FeedbackController(registry, free.toString(), 0).feedback(vote);
    assertEquals(2, Files.readAllLines(free).size(), "zero: never set aside");
    assertFalse(Files.exists(dir.resolve("free.jsonl.1")));
  }
}
