package com.lantz.airouter.conversations;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@DisplayName("ConversationStore")
class ConversationStoreTest {

  /** Per-test isolated directory — mirrors ImageControllerTest's approach to filesystem tests. */
  @TempDir Path dir;

  private ConversationStore store;

  @BeforeEach
  void setUp() {
    store = new ConversationStore(dir.toString(), new ObjectMapper());
  }

  private ConversationMessage msg(final String role, final String content) {
    return new ConversationMessage(role, content, null);
  }

  @Nested
  @DisplayName("list")
  class ListTest {

    @Test
    @DisplayName("returns empty list when the directory doesn't exist yet")
    void emptyWhenDirMissing() {
      assertTrue(store.list().isEmpty());
    }

    @Test
    @DisplayName("returns saved conversations, most recently updated first")
    void returnsNewestFirst() throws Exception {
      store.save("c1", "First", List.of(msg("user", "hi")));
      Thread.sleep(5);
      store.save("c2", "Second", List.of(msg("user", "hello")));

      final List<ConversationRecord> result = store.list();

      assertEquals(List.of("c2", "c1"), result.stream().map(ConversationRecord::id).toList());
    }

    @Test
    @DisplayName("skips unreadable files instead of failing the whole listing")
    void skipsUnreadableFiles() throws Exception {
      store.save("good", "Good", List.of(msg("user", "hi")));
      Files.writeString(dir.resolve("bad.json"), "{ not valid json");

      final List<ConversationRecord> result = store.list();

      assertEquals(1, result.size());
      assertEquals("good", result.get(0).id());
    }

    @Test
    @DisplayName("ignores non-.json files in the directory")
    void ignoresNonJsonFiles() throws Exception {
      store.save("good", "Good", List.of(msg("user", "hi")));
      Files.writeString(dir.resolve("notes.txt"), "irrelevant");

      assertEquals(1, store.list().size());
    }
  }

  @Nested
  @DisplayName("save")
  class SaveTest {

    @Test
    @DisplayName("creates a new conversation and stamps updatedAt")
    void createsNew() {
      final long before = System.currentTimeMillis();
      final ConversationRecord saved = store.save("c1", "Hello", List.of(msg("user", "hi")));

      assertAll(
          () -> assertEquals("c1", saved.id()),
          () -> assertEquals("Hello", saved.title()),
          () -> assertEquals(1, saved.messages().size()),
          () -> assertTrue(saved.updatedAt() >= before));
    }

    @Test
    @DisplayName("overwrites an existing conversation with the same id")
    void overwritesExisting() {
      store.save("c1", "First title", List.of(msg("user", "one")));
      final ConversationRecord updated =
          store.save("c1", "New title", List.of(msg("user", "one"), msg("assistant", "two")));

      final List<ConversationRecord> all = store.list();
      assertEquals(1, all.size());
      assertEquals("New title", updated.title());
      assertEquals(2, updated.messages().size());
    }

    @Test
    @DisplayName("preserves image data URLs on messages")
    void preservesImages() {
      final ConversationMessage withImage =
          new ConversationMessage("user", "look", List.of("data:image/png;base64,AAA"));
      final ConversationRecord saved = store.save("c1", "Img", List.of(withImage));

      assertEquals(List.of("data:image/png;base64,AAA"), saved.messages().get(0).images());
    }

    @Test
    @DisplayName("rejects a path-traversal id")
    void rejectsPathTraversalId() {
      assertThrows(IllegalArgumentException.class, () -> store.save("../evil", "x", List.of()));
    }

    @Test
    @DisplayName("rejects a blank id")
    void rejectsBlankId() {
      assertThrows(IllegalArgumentException.class, () -> store.save("  ", "x", List.of()));
    }
  }

  @Nested
  @DisplayName("rename")
  class RenameTest {

    @Test
    @DisplayName("changes the title without touching stored messages")
    void renamesWithoutTouchingMessages() {
      store.save("c1", "Old title", List.of(msg("user", "keep me")));

      final Optional<ConversationRecord> renamed = store.rename("c1", "New title");

      assertTrue(renamed.isPresent());
      assertEquals("New title", renamed.get().title());
      assertEquals(1, renamed.get().messages().size());
      assertEquals("keep me", renamed.get().messages().get(0).content());
    }

    @Test
    @DisplayName("bumps updatedAt on rename")
    void bumpsUpdatedAt() throws Exception {
      final ConversationRecord original = store.save("c1", "Old", List.of());
      Thread.sleep(5);
      final ConversationRecord renamed = store.rename("c1", "New").orElseThrow();

      assertTrue(renamed.updatedAt() > original.updatedAt());
    }

    @Test
    @DisplayName("returns empty for an unknown id")
    void emptyForUnknownId() {
      assertTrue(store.rename("nonexistent", "New").isEmpty());
    }

    @Test
    @DisplayName("rejects a path-traversal id")
    void rejectsPathTraversalId() {
      assertThrows(IllegalArgumentException.class, () -> store.rename("../evil", "x"));
    }
  }

  @Nested
  @DisplayName("delete")
  class DeleteTest {

    @Test
    @DisplayName("deletes an existing conversation and returns true")
    void deletesExisting() {
      store.save("c1", "Bye", List.of());
      assertTrue(store.delete("c1"));
      assertTrue(store.list().isEmpty());
    }

    @Test
    @DisplayName("returns false for an unknown id")
    void falseForUnknownId() {
      assertFalse(store.delete("nonexistent"));
    }

    @Test
    @DisplayName("rejects a path-traversal id")
    void rejectsPathTraversalId() {
      assertThrows(IllegalArgumentException.class, () -> store.delete("../evil"));
    }
  }
}
