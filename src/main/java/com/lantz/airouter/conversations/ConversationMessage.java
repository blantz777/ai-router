package com.lantz.airouter.conversations;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.List;

/**
 * One persisted chat turn — mirrors the shape the spock chat client sends to the LLM provider
 * (role/content/images), deliberately excluding client-only UI state such as {@code pending} or
 * {@code duration}.
 *
 * @param role {@code "user"}, {@code "assistant"}, or {@code "system"}
 * @param content the message text
 * @param images data-URL strings for any attached images; empty (never {@code null}) when there are
 *     none
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record ConversationMessage(String role, String content, List<String> images) {

  /** Defaults a {@code null} {@code images} list to empty and makes it unmodifiable. */
  public ConversationMessage {
    // NOPMD - UnusedAssignment: this reassignment is what populates the record component in a
    // compact constructor; PMD 7.3.0 doesn't recognize that idiom.
    images = images == null ? List.of() : List.copyOf(images); // NOPMD
  }
}
