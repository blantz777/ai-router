package com.lantz.airouter.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lantz.airouter.feedback.RequestTrace;
import com.lantz.airouter.registry.BackendEntry;
import com.lantz.airouter.registry.BackendRegistry;
import com.lantz.airouter.registry.BackendType;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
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
}
