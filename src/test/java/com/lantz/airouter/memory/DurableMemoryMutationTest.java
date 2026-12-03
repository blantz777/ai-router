package com.lantz.airouter.memory;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.output.Response;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** {@link DurableMemory} with chosen vectors: scoring, thresholds, ties and saving. */
@DisplayName("DurableMemory with fixed vectors")
class DurableMemoryMutationTest {

  private static final Clock CLOCK =
      Clock.fixed(Instant.parse("2026-11-22T12:00:00Z"), ZoneOffset.UTC);

  /** Gives each known text its vector, anything else (0, 0, 1); remembers what it embedded. */
  private static final class FixedModel implements EmbeddingModel {
    final Map<String, float[]> vectors = new HashMap<>();
    final List<String> embedded = new ArrayList<>();

    FixedModel with(final String text, final float... vector) {
      vectors.put(text, vector);
      return this;
    }

    @Override
    public Response<List<Embedding>> embedAll(final List<TextSegment> segments) {
      return Response.from(
          segments.stream()
              .map(
                  s -> {
                    embedded.add(s.text());
                    return Embedding.from(vectors.getOrDefault(s.text(), new float[] {0, 0, 1}));
                  })
              .toList());
    }
  }

  @TempDir Path dir;

  private DurableMemory open(
      final FixedModel model, final double minScore, final double forgetMinScore) {
    return new DurableMemory(
        dir.resolve("facts.json"),
        model,
        new DurableMemory.Settings(10, 1, minScore, forgetMinScore, 500),
        CLOCK);
  }

  private static List<String> texts(final List<DurableMemory.Fact> facts) {
    return facts.stream().map(DurableMemory.Fact::text).toList();
  }

  @Test
  @DisplayName("facts rank by cosine, whatever their vectors' lengths")
  void cosineIgnoresLength() {
    final FixedModel model =
        new FixedModel()
            .with("prompt", 1, 0, 0)
            .with("far but long", 8, 6, 0)
            .with("near and short", 0.9f, 0.43589f, 0);
    final DurableMemory memory = open(model, 0.0, 0.6);
    memory.add("far but long");
    memory.add("near and short");
    assertEquals(List.of("near and short"), texts(memory.relevant("prompt")));
  }

  @Test
  @DisplayName("a zero vector on either side scores 0, not NaN")
  void zeroVectors() {
    final FixedModel model =
        new FixedModel().with("zero", 0, 0, 0).with("prompt", 1, 0, 0).with("empty", 0, 0, 0);
    final DurableMemory memory = open(model, 0.0, 0.6);
    memory.add("empty");
    assertAll(
        () -> assertEquals(List.of("empty"), texts(memory.relevant("zero"))),
        () -> assertEquals(List.of("empty"), texts(memory.relevant("prompt"))));
    final DurableMemory solid =
        new DurableMemory(
            dir.resolve("solid.json"),
            model,
            new DurableMemory.Settings(10, 1, 0.0, 0.6, 500),
            CLOCK);
    solid.add("solid");
    assertEquals(List.of("solid"), texts(solid.relevant("zero")));
  }

  @Test
  @DisplayName("a fact at exactly the minimum score is relevant")
  void minScoreInclusive() {
    final FixedModel model = new FixedModel().with("prompt", 1, 0, 0).with("same", 1, 0, 0);
    final DurableMemory memory = open(model, 1.0, 0.6);
    memory.add("same");
    assertEquals(List.of("same"), texts(memory.relevant("prompt")));
  }

  @Test
  @DisplayName("a long prompt is embedded by its first 2000 characters")
  void longPromptCut() {
    final FixedModel model = new FixedModel();
    final DurableMemory memory = open(model, 0.0, 0.6);
    memory.add("a fact");
    memory.relevant("y".repeat(2001));
    assertEquals(2000, model.embedded.get(model.embedded.size() - 1).length());
  }

  @Test
  @DisplayName("delete saves only when it removed a fact")
  void deleteSaves() {
    final FixedModel model = new FixedModel();
    final DurableMemory fresh = open(model, 0.0, 0.6);
    assertFalse(fresh.delete("nope"));
    assertFalse(Files.exists(dir.resolve("facts.json")), "nothing to write");

    final DurableMemory.Fact fact = fresh.add("a fact");
    fresh.add("another fact");
    assertTrue(fresh.delete(fact.id()));
    assertEquals(List.of("another fact"), texts(open(model, 0.0, 0.6).all()));
  }

  @Test
  @DisplayName("forget: a fact containing the words wins, the first of a tie, at the bar exactly")
  void forget() {
    final FixedModel model =
        new FixedModel()
            .with("cat", 1, 0, 0)
            .with("cat one", 0, 1, 0)
            .with("cat two", 0, 1, 0)
            .with("dog", 0, 1, 0);
    final DurableMemory memory = open(model, 0.0, 1.0);
    memory.add("cat one");
    memory.add("cat two");
    memory.add("dog");
    assertAll(
        () ->
            assertEquals(Optional.of("OK, I've forgotten: cat one."), memory.command("forget cat")),
        () -> assertEquals(List.of("cat two", "dog"), texts(memory.all())));
  }

  @Test
  @DisplayName("forget with no facts says so, whatever the bar")
  void forgetNothing() {
    final DurableMemory memory = open(new FixedModel(), 0.0, -2.0);
    assertEquals(
        Optional.of("I don't have anything like that to forget."), memory.command("forget cat"));
  }
}
