package com.lantz.airouter.controller;

import com.lantz.airouter.conversations.ConversationMessage;
import com.lantz.airouter.conversations.ConversationRecord;
import com.lantz.airouter.conversations.ConversationStore;
import java.util.List;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Backend persistence for the spock chat client's conversation list — see {@link
 * ConversationStore}.
 *
 * <p>Same-origin relative paths only (no base URL, no auth) — this is the router's own storage for
 * its own bundled chat client, independent of whichever LLM provider the client is configured to
 * talk to for completions.
 *
 * <h2>Endpoints</h2>
 *
 * <ul>
 *   <li>{@code GET /api/conversations} — list every stored conversation, newest first.
 *   <li>{@code PUT /api/conversations/{id}} — create or fully replace a conversation's title and
 *       messages.
 *   <li>{@code PATCH /api/conversations/{id}} — rename only; the stored messages are untouched.
 *   <li>{@code DELETE /api/conversations/{id}} — delete a conversation.
 * </ul>
 */
@RestController
@RequestMapping("/api/conversations")
public class ConversationController {

  private final ConversationStore store;

  /**
   * Creates a {@code ConversationController} backed by the given store.
   *
   * @param store the persistence layer
   */
  public ConversationController(final ConversationStore store) {
    this.store = store;
  }

  /**
   * Lists every stored conversation.
   *
   * @return conversations ordered most recently updated first
   */
  @GetMapping
  public List<ConversationRecord> list() {
    return store.list();
  }

  /**
   * Creates or fully replaces a conversation.
   *
   * @param id the conversation id from the URL path
   * @param body the title and full message list to store
   * @return the saved record with its server-stamped {@code updatedAt}, or 400 if {@code id} is
   *     invalid
   */
  @PutMapping("/{id}")
  public ResponseEntity<ConversationRecord> save(
      @PathVariable final String id, @RequestBody final UpsertRequest body) {
    try {
      return ResponseEntity.ok(store.save(id, body.title(), body.messages()));
    } catch (IllegalArgumentException e) {
      return ResponseEntity.badRequest().build();
    }
  }

  /**
   * Renames a conversation without touching its messages.
   *
   * @param id the conversation id from the URL path
   * @param body the new title
   * @return the renamed record, 404 if no such conversation exists, or 400 if {@code id} is invalid
   */
  @PatchMapping("/{id}")
  public ResponseEntity<ConversationRecord> rename(
      @PathVariable final String id, @RequestBody final RenameRequest body) {
    try {
      return store
          .rename(id, body.title())
          .map(ResponseEntity::ok)
          .orElseGet(() -> ResponseEntity.notFound().build());
    } catch (IllegalArgumentException e) {
      return ResponseEntity.badRequest().build();
    }
  }

  /**
   * Deletes a conversation.
   *
   * @param id the conversation id from the URL path
   * @return 204 if deleted, 404 if it didn't exist, or 400 if {@code id} is invalid
   */
  @DeleteMapping("/{id}")
  public ResponseEntity<Void> delete(@PathVariable final String id) {
    try {
      return store.delete(id)
          ? ResponseEntity.noContent().build()
          : ResponseEntity.notFound().build();
    } catch (IllegalArgumentException e) {
      return ResponseEntity.badRequest().build();
    }
  }

  /**
   * Request body for {@link #save}.
   *
   * @param title the conversation title
   * @param messages the full message history
   */
  public record UpsertRequest(String title, List<ConversationMessage> messages) {}

  /**
   * Request body for {@link #rename}.
   *
   * @param title the new title
   */
  public record RenameRequest(String title) {}
}
