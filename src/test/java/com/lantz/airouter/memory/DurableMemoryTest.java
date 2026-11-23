package com.lantz.airouter.memory;

import static org.junit.jupiter.api.Assertions.*;

import com.lantz.rag.RagModels;
import dev.langchain4j.model.embedding.EmbeddingModel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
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
    assertThrows(IllegalArgumentException.class, () -> memory.add(" . "));
    assertThrows(IllegalArgumentException.class, () -> memory.add(null));
    String id = memory.all().get(0).id();
    assertTrue(memory.delete(id));
    assertFalse(memory.delete(id));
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
}
