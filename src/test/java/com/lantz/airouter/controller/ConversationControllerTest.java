package com.lantz.airouter.controller;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.lantz.airouter.conversations.ConversationMessage;
import com.lantz.airouter.conversations.ConversationRecord;
import com.lantz.airouter.conversations.ConversationStore;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

@ExtendWith(MockitoExtension.class)
@DisplayName("ConversationController")
class ConversationControllerTest {

  @Mock private ConversationStore store;

  private ConversationController controller;

  @BeforeEach
  void setUp() {
    controller = new ConversationController(store);
  }

  private ConversationRecord record(final String id, final String title) {
    return new ConversationRecord(id, title, List.of(), 123L);
  }

  @Nested
  @DisplayName("list")
  class ListTest {

    @Test
    @DisplayName("delegates to the store")
    void delegates() {
      final List<ConversationRecord> conversations = List.of(record("c1", "One"));
      when(store.list()).thenReturn(conversations);

      assertEquals(conversations, controller.list());
    }
  }

  @Nested
  @DisplayName("save")
  class SaveTest {

    @Test
    @DisplayName("returns 200 with the saved record")
    void returnsSavedRecord() {
      final List<ConversationMessage> messages =
          List.of(new ConversationMessage("user", "hi", null));
      final ConversationRecord saved = record("c1", "Hello");
      when(store.save("c1", "Hello", messages)).thenReturn(saved);

      final ResponseEntity<ConversationRecord> result =
          controller.save("c1", new ConversationController.UpsertRequest("Hello", messages));

      assertAll(
          () -> assertEquals(HttpStatus.OK, result.getStatusCode()),
          () -> assertEquals(saved, result.getBody()));
    }

    @Test
    @DisplayName("returns 400 for an invalid id")
    void returns400ForInvalidId() {
      when(store.save(eq("../evil"), any(), any()))
          .thenThrow(new IllegalArgumentException("bad id"));

      final ResponseEntity<ConversationRecord> result =
          controller.save("../evil", new ConversationController.UpsertRequest("x", List.of()));

      assertEquals(HttpStatus.BAD_REQUEST, result.getStatusCode());
    }
  }

  @Nested
  @DisplayName("rename")
  class RenameTest {

    @Test
    @DisplayName("returns 200 with the renamed record")
    void returnsRenamedRecord() {
      final ConversationRecord renamed = record("c1", "New title");
      when(store.rename("c1", "New title")).thenReturn(Optional.of(renamed));

      final ResponseEntity<ConversationRecord> result =
          controller.rename("c1", new ConversationController.RenameRequest("New title"));

      assertAll(
          () -> assertEquals(HttpStatus.OK, result.getStatusCode()),
          () -> assertEquals(renamed, result.getBody()));
    }

    @Test
    @DisplayName("returns 404 for an unknown id")
    void returns404ForUnknownId() {
      when(store.rename("nonexistent", "New")).thenReturn(Optional.empty());

      final ResponseEntity<ConversationRecord> result =
          controller.rename("nonexistent", new ConversationController.RenameRequest("New"));

      assertEquals(HttpStatus.NOT_FOUND, result.getStatusCode());
    }

    @Test
    @DisplayName("returns 400 for an invalid id")
    void returns400ForInvalidId() {
      when(store.rename(eq("../evil"), any())).thenThrow(new IllegalArgumentException("bad id"));

      final ResponseEntity<ConversationRecord> result =
          controller.rename("../evil", new ConversationController.RenameRequest("x"));

      assertEquals(HttpStatus.BAD_REQUEST, result.getStatusCode());
    }
  }

  @Nested
  @DisplayName("delete")
  class DeleteTest {

    @Test
    @DisplayName("returns 204 when deleted")
    void returns204WhenDeleted() {
      when(store.delete("c1")).thenReturn(true);

      assertEquals(HttpStatus.NO_CONTENT, controller.delete("c1").getStatusCode());
    }

    @Test
    @DisplayName("returns 404 when the conversation doesn't exist")
    void returns404WhenMissing() {
      when(store.delete("nonexistent")).thenReturn(false);

      assertEquals(HttpStatus.NOT_FOUND, controller.delete("nonexistent").getStatusCode());
    }

    @Test
    @DisplayName("returns 400 for an invalid id")
    void returns400ForInvalidId() {
      when(store.delete("../evil")).thenThrow(new IllegalArgumentException("bad id"));

      assertEquals(HttpStatus.BAD_REQUEST, controller.delete("../evil").getStatusCode());
    }
  }
}
