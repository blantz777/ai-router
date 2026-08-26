package com.lantz.airouter.conversations;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * JSON-file-backed store for chat conversations — one file per conversation under {@code
 * conversations.dir} (default {@code ~/.ai-router/conversations}), named {@code {id}.json}.
 *
 * <p>Chosen over a single combined file so a title-only {@link #rename} never has to read or
 * rewrite any conversation other than the one being renamed, and so a {@link #save} of one active
 * conversation (which may carry large inline base64 images) never touches the others.
 *
 * <p>All operations are {@code synchronized} — traffic from a single-user chat client is far below
 * where finer-grained per-id locking would matter.
 */
@Component
public class ConversationStore {

  private static final Logger log = LoggerFactory.getLogger(ConversationStore.class);

  private final Path dir;
  private final ObjectMapper mapper;

  /**
   * Creates a {@code ConversationStore} rooted at the given directory. The directory is created
   * lazily on first {@link #save}, not at construction time.
   *
   * @param dir directory conversations are stored in (default {@code ~/.ai-router/conversations},
   *     configurable via {@code conversations.dir})
   * @param mapper shared Jackson mapper
   */
  public ConversationStore(
      @Value("${conversations.dir:${user.home}/.ai-router/conversations}") final String dir,
      final ObjectMapper mapper) {
    this.dir = Path.of(dir);
    this.mapper = mapper;
  }

  /**
   * Returns every stored conversation, most recently updated first. Files that fail to parse are
   * skipped and logged rather than failing the whole listing.
   *
   * @return the conversation list; empty if the store directory doesn't exist yet
   */
  public List<ConversationRecord> list() {
    synchronized (this) {
      if (!Files.isDirectory(dir)) return List.of();
      final List<ConversationRecord> result = new ArrayList<>();
      try (Stream<Path> stream = Files.list(dir)) {
        for (final Path file : stream.filter(p -> p.toString().endsWith(".json")).toList()) {
          try {
            result.add(mapper.readValue(file.toFile(), ConversationRecord.class));
          } catch (IOException e) {
            log.warn(
                "ConversationStore: skipping unreadable file {}: {}",
                file.getFileName(),
                e.getMessage());
          }
        }
      } catch (IOException e) {
        log.warn("ConversationStore: list scan failed: {}", e.getMessage());
        return List.of();
      }
      result.sort(Comparator.comparingLong(ConversationRecord::updatedAt).reversed());
      return result;
    }
  }

  /**
   * Creates or fully replaces a conversation's title and messages. {@code updatedAt} is always
   * server-stamped to the current time, regardless of what the client sends.
   *
   * @param id the conversation id; must not contain path separators
   * @param title the conversation title
   * @param messages the full message history
   * @return the saved record, including the server-stamped timestamp
   * @throws IllegalArgumentException if {@code id} is blank or looks like a path-traversal attempt
   */
  public ConversationRecord save(
      final String id, final String title, final List<ConversationMessage> messages) {
    synchronized (this) {
      final ConversationRecord record =
          new ConversationRecord(id, title, messages, Instant.now().toEpochMilli());
      writeRecord(fileFor(id), record);
      return record;
    }
  }

  /**
   * Renames a conversation without touching its stored messages — reads the existing file, swaps
   * only the title, and re-stamps {@code updatedAt}.
   *
   * @param id the conversation id
   * @param title the new title
   * @return the renamed record, or {@link Optional#empty()} if no conversation with that id exists
   * @throws IllegalArgumentException if {@code id} is blank or looks like a path-traversal attempt
   */
  public Optional<ConversationRecord> rename(final String id, final String title) {
    synchronized (this) {
      final Path file = fileFor(id);
      if (!Files.isRegularFile(file)) return Optional.empty();
      final ConversationRecord existing;
      try {
        existing = mapper.readValue(file.toFile(), ConversationRecord.class);
      } catch (IOException e) {
        log.warn("ConversationStore: rename failed to read {}: {}", id, e.getMessage());
        return Optional.empty();
      }
      final ConversationRecord renamed =
          new ConversationRecord(id, title, existing.messages(), Instant.now().toEpochMilli());
      writeRecord(file, renamed);
      return Optional.of(renamed);
    }
  }

  /**
   * Deletes a conversation. A no-op (returning {@code false}) if it doesn't exist.
   *
   * @param id the conversation id
   * @return {@code true} if a file was deleted
   * @throws IllegalArgumentException if {@code id} is blank or looks like a path-traversal attempt
   */
  public boolean delete(final String id) {
    synchronized (this) {
      try {
        return Files.deleteIfExists(fileFor(id));
      } catch (IOException e) {
        log.warn("ConversationStore: delete failed for {}: {}", id, e.getMessage());
        return false;
      }
    }
  }

  private Path fileFor(final String id) {
    if (id == null || id.isBlank() || id.contains("/") || id.contains("\\") || id.contains("..")) {
      throw new IllegalArgumentException("Invalid conversation id: " + id);
    }
    return dir.resolve(id + ".json");
  }

  private void writeRecord(final Path file, final ConversationRecord record) {
    try {
      Files.createDirectories(dir);
      mapper.writerWithDefaultPrettyPrinter().writeValue(file.toFile(), record);
    } catch (IOException e) {
      throw new UncheckedIOException("ConversationStore: failed to write " + file.getFileName(), e);
    }
  }
}
