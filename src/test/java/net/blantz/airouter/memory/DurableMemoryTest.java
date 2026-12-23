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

import static org.junit.jupiter.api.Assertions.*;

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
import net.blantz.airouter.config.LogCapture;
import net.blantz.rag.RagModels;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@DisplayName("DurableMemory")
class DurableMemoryTest {

  private static EmbeddingModel model;
  private static final DurableMemory.Settings SETTINGS =
      new DurableMemory.Settings(3, 2, 0.45, 0.6, 60);
  private static final Clock CLOCK =
      Clock.fixed(Instant.parse("2026-11-22T12:00:00Z"), ZoneOffset.UTC);

  @TempDir Path dir;

  @BeforeAll
  static void loadModel() {
    model = RagModels.embeddingModel();
  }

  private DurableMemory open() {
    return new DurableMemory(dir.resolve("m/facts.json"), model, SETTINGS, CLOCK);
  }

  @Test
  @DisplayName("remember stores a fact, kept across a reopen; the same text twice is kept once")
  void remembers() {
    DurableMemory memory = open();
    assertEquals(
        Optional.of("OK, I'll remember that: my favourite language is Java."),
        memory.command("Remember that my favourite language is Java."));
    assertEquals(
        Optional.of("OK, I'll remember that: my favourite language is Java."),
        memory.command("please remember: my favourite language is Java"));
    DurableMemory reopened = open();
    assertEquals(1, reopened.all().size());
    assertEquals("2026-11-22T12:00:00Z", reopened.all().get(0).created());
  }

  @Test
  @DisplayName("relevant facts are added to a prompt, others not; unrelated prompts get none")
  void addsRelevantFacts() {
    DurableMemory memory = open();
    memory.add("My favourite programming language is Java");
    memory.add("My cat is called Tribble");
    String prompt = "Which programming language do I like best?";
    String with = memory.withFacts(prompt);
    assertTrue(with.startsWith(prompt + "\n\n<memory>\n"), with);
    assertTrue(with.contains("- My favourite programming language is Java"), with);
    assertFalse(with.contains("Tribble"), with);
    assertEquals("How do I bake bread?", memory.withFacts("How do I bake bread?"));
    assertEquals("", memory.block(""));
    assertEquals(List.of(), memory.relevant(null));
  }

  @Test
  @DisplayName("forget removes the closest fact, or says there is none; list shows all")
  void forgetsAndLists() {
    DurableMemory memory = open();
    assertEquals(
        Optional.of("I haven't been asked to remember anything yet."),
        memory.command("What do you remember?"));
    assertEquals(
        Optional.of("I don't have anything like that to forget."),
        memory.command("forget the weather"));
    memory.add("I deploy the router with deploy.sh");
    memory.add("My cat is called Tribble");
    assertEquals(
        Optional.of(
            "What I remember:\n- I deploy the router with deploy.sh\n- My cat is called Tribble"),
        memory.command("what do you remember about me?"));
    assertEquals(
        Optional.of("OK, I've forgotten: My cat is called Tribble."),
        memory.command("Forget that my cat is called Tribble"));
    assertEquals(
        Optional.of("I don't have anything like that to forget."),
        memory.command("forget about quantum chromodynamics"));
    assertEquals(1, memory.all().size());
  }

  @Test
  @DisplayName("not a command: questions, other messages, null")
  void notCommands() {
    DurableMemory memory = open();
    assertEquals(Optional.empty(), memory.command("remember when we fixed the router?"));
    assertEquals(Optional.empty(), memory.command("Do you remember my cat?"));
    assertEquals(Optional.empty(), memory.command("hello"));
    assertEquals(Optional.empty(), memory.command(null));
    assertTrue(memory.all().isEmpty());
  }

  @Test
  @DisplayName("oldest facts go past the limit; long facts are cut; blank is refused; delete")
  void limits() {
    DurableMemory memory = open();
    for (int i = 1; i <= 4; i++) memory.add("fact number " + i);
    assertEquals(
        List.of("fact number 2", "fact number 3", "fact number 4"),
        memory.all().stream().map(DurableMemory.Fact::text).toList());
    assertEquals(60, memory.add("x".repeat(100)).text().length());
    assertEquals(
        "nothing to remember",
        assertThrows(IllegalArgumentException.class, () -> memory.add(" . ")).getMessage());
    assertEquals(
        "nothing to remember",
        assertThrows(IllegalArgumentException.class, () -> memory.add(null)).getMessage());
    String id = memory.all().get(0).id();
    assertTrue(memory.delete(id));
    assertFalse(memory.delete(id));
  }

  @Test
  @DisplayName(
      "a store with no file yet opens empty without a word; a blank prompt matches nothing")
  void aMissingFileIsNotAReadFailureAndABlankPromptMatchesNothing() {
    try (LogCapture log = new LogCapture(DurableMemory.class)) {
      DurableMemory memory = open();
      assertEquals(List.of(), log.lines());
      memory.add("My cat is called Tribble");
      assertEquals(List.of(), memory.relevant(""));
      assertEquals(List.of(), memory.relevant("   "));
    }
  }

  @Test
  @DisplayName("an unreadable file starts empty; an unwritable folder keeps the facts in memory")
  void badFiles() throws Exception {
    Files.createDirectories(dir.resolve("m"));
    Files.writeString(dir.resolve("m/facts.json"), "not json");
    DurableMemory memory = open();
    assertTrue(memory.all().isEmpty());
    Path blocked = dir.resolve("blocked");
    Files.writeString(blocked, "a file where the folder should be");
    DurableMemory unsaved =
        new DurableMemory(blocked.resolve("facts.json"), model, SETTINGS, CLOCK);
    unsaved.add("still kept");
    assertEquals(1, unsaved.all().size());
  }

  /**
   * With vectors chosen by hand, so a score is known exactly: how facts are ranked, where the bars
   * lie and what is saved.
   */
  @Nested
  @DisplayName("with chosen vectors")
  class WithChosenVectors {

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

    private DurableMemory open(
        final String file,
        final FixedModel fixed,
        final double minScore,
        final double forgetMinScore) {
      return new DurableMemory(
          dir.resolve(file),
          fixed,
          new DurableMemory.Settings(10, 1, minScore, forgetMinScore, 500),
          CLOCK);
    }

    private DurableMemory open(
        final FixedModel fixed, final double minScore, final double forgetMinScore) {
      return open("facts.json", fixed, minScore, forgetMinScore);
    }

    private static List<String> texts(final List<DurableMemory.Fact> facts) {
      return facts.stream().map(DurableMemory.Fact::text).toList();
    }

    @Test
    @DisplayName("facts rank by cosine, whatever their vectors' lengths")
    void factsRankByDirectionNotByTheLengthOfTheirVectors() {
      final FixedModel fixed =
          new FixedModel()
              .with("prompt", 1, 0, 0)
              .with("far but long", 8, 6, 0)
              .with("near and short", 0.9f, 0.43589f, 0);
      final DurableMemory memory = open(fixed, 0.0, 0.6);
      memory.add("far but long");
      memory.add("near and short");
      assertEquals(List.of("near and short"), texts(memory.relevant("prompt")));
    }

    @Test
    @DisplayName("a zero vector on either side scores 0, not NaN")
    void aZeroVectorOnEitherSideScoresNothing() {
      final FixedModel fixed =
          new FixedModel().with("zero", 0, 0, 0).with("prompt", 1, 0, 0).with("empty", 0, 0, 0);
      final DurableMemory memory = open(fixed, 0.0, 0.6);
      memory.add("empty");
      assertAll(
          () -> assertEquals(List.of("empty"), texts(memory.relevant("zero"))),
          () -> assertEquals(List.of("empty"), texts(memory.relevant("prompt"))));
      final DurableMemory solid = open("solid.json", fixed, 0.0, 0.6);
      solid.add("solid");
      assertEquals(List.of("solid"), texts(solid.relevant("zero")));
    }

    @Test
    @DisplayName("a fact at exactly the minimum score is relevant")
    void aFactAtExactlyTheMinimumScoreIsRelevant() {
      final FixedModel fixed = new FixedModel().with("prompt", 1, 0, 0).with("same", 1, 0, 0);
      final DurableMemory memory = open(fixed, 1.0, 0.6);
      memory.add("same");
      assertEquals(List.of("same"), texts(memory.relevant("prompt")));
    }

    @Test
    @DisplayName("a long prompt is embedded by its first 2000 characters")
    void aLongPromptIsEmbeddedByItsFirst2000Characters() {
      final FixedModel fixed = new FixedModel();
      final DurableMemory memory = open(fixed, 0.0, 0.6);
      memory.add("a fact");
      memory.relevant("y".repeat(2001));
      assertEquals(2000, fixed.embedded.get(fixed.embedded.size() - 1).length());
    }

    @Test
    @DisplayName("delete saves only when it removed a fact")
    void deleteSavesOnlyWhenItRemovedAFact() {
      final FixedModel fixed = new FixedModel();
      final DurableMemory fresh = open(fixed, 0.0, 0.6);
      assertFalse(fresh.delete("nope"));
      assertFalse(Files.exists(dir.resolve("facts.json")), "nothing to write");

      final DurableMemory.Fact fact = fresh.add("a fact");
      fresh.add("another fact");
      assertTrue(fresh.delete(fact.id()));
      assertEquals(List.of("another fact"), texts(open(fixed, 0.0, 0.6).all()));
    }

    @Test
    @DisplayName("forget: a fact containing the words wins, the first of a tie, at the bar exactly")
    void forgetTakesTheFirstFactThatContainsTheWordsEvenAtTheBarExactly() {
      final FixedModel fixed =
          new FixedModel()
              .with("cat", 1, 0, 0)
              .with("cat one", 0, 1, 0)
              .with("cat two", 0, 1, 0)
              .with("dog", 0, 1, 0);
      final DurableMemory memory = open(fixed, 0.0, 1.0);
      memory.add("cat one");
      memory.add("cat two");
      memory.add("dog");
      assertAll(
          () ->
              assertEquals(
                  Optional.of("OK, I've forgotten: cat one."), memory.command("forget cat")),
          () -> assertEquals(List.of("cat two", "dog"), texts(memory.all())));
    }

    @Test
    @DisplayName("forget with no facts says so, whatever the bar")
    void withNoFactsThereIsNothingToForgetWhateverTheBar() {
      final DurableMemory memory = open(new FixedModel(), 0.0, -2.0);
      assertEquals(
          Optional.of("I don't have anything like that to forget."), memory.command("forget cat"));
    }
  }
}
