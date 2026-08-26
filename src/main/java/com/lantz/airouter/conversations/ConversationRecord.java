package com.lantz.airouter.conversations;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.List;

/**
 * One persisted chat conversation, as stored by {@link ConversationStore} — one JSON file per
 * conversation, named {@code {id}.json}.
 *
 * @param id the client-generated conversation id (e.g. {@code "c1735142400000"})
 * @param title the conversation's display title, editable independently of its messages
 * @param messages the full message history; empty (never {@code null})
 * @param updatedAt epoch-millis timestamp, stamped by the server on every save or rename — never
 *     trusted from the client
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ConversationRecord(
    String id, String title, List<ConversationMessage> messages, long updatedAt) {

  /** Defaults a {@code null} {@code messages} list to empty and makes it unmodifiable. */
  public ConversationRecord {
    // NOPMD - UnusedAssignment: this reassignment is what populates the record component in a
    // compact constructor; PMD 7.3.0 doesn't recognize that idiom.
    messages = messages == null ? List.of() : List.copyOf(messages); // NOPMD
  }
}
