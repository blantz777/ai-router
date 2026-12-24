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

import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.store.memory.chat.ChatMemoryStore;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * In-memory {@link ChatMemoryStore} that holds per-session chat histories with idle-eviction.
 *
 * <p>Each entry is keyed by the LangChain4j memory ID (typically a session string such as {@code
 * "openwebui:abc123"} or {@code "claude:a1b2c3d4e5f6g7h8"}) and stores the message list together
 * with the time of last access.
 *
 * <p>A background daemon thread runs every 5 minutes and removes sessions that have been idle for
 * longer than {@code memory.session-timeout-minutes} (default: 30 minutes).
 *
 * <p>All operations are thread-safe via {@link java.util.concurrent.ConcurrentHashMap}.
 */
@Component
public class SessionMemoryStore implements ChatMemoryStore {

  private record Session(List<ChatMessage> messages, Instant lastAccess) {}

  private final Map<Object, Session> store = new ConcurrentHashMap<>();
  private final long timeoutMinutes;
  private volatile java.util.function.Consumer<Object> onRemove = id -> {};

  /** How many sessions are kept when nothing says otherwise. */
  static final int DEFAULT_MAX_SESSIONS = 2000;

  private final int maxSessions;

  /**
   * Creates the store with the default size cap.
   *
   * @param timeoutMinutes idle timeout in minutes before a session is evicted
   */
  public SessionMemoryStore(final long timeoutMinutes) {
    this(timeoutMinutes, DEFAULT_MAX_SESSIONS);
  }

  /**
   * Creates the store and starts the background eviction scheduler.
   *
   * @param timeoutMinutes idle timeout in minutes before a session is evicted (property: {@code
   *     memory.session-timeout-minutes}, default: {@code 30})
   * @param maxSessions how many sessions are kept at once (property: {@code memory.max-sessions},
   *     default: {@code 2000}); past it the ones used longest ago go first, so a client that opens
   *     a new session with every request can't fill the heap inside the idle timeout
   *     (Ai-router#43). Zero or less: no cap
   */
  @org.springframework.beans.factory.annotation.Autowired
  public SessionMemoryStore(
      @Value("${memory.session-timeout-minutes:30}") final long timeoutMinutes,
      @Value("${memory.max-sessions:2000}") final int maxSessions) {
    this.maxSessions = maxSessions;
    this.timeoutMinutes = timeoutMinutes;
    final ScheduledExecutorService evictionScheduler =
        Executors.newSingleThreadScheduledExecutor(
            r -> {
              final Thread t = new Thread(r, "session-eviction");
              t.setDaemon(true);
              return t;
            });
    // Fire-and-forget: runs until the daemon scheduler stops.
    final ScheduledFuture<?> unused =
        evictionScheduler.scheduleAtFixedRate(this::evictExpiredSessions, 5, 5, TimeUnit.MINUTES);
  }

  /**
   * Returns the message list for the given session, refreshing its last-access timestamp. Returns
   * an empty list if the session does not exist.
   *
   * @param memoryId the session key
   * @return a defensive copy of the stored message list, never {@code null}
   */
  @Override
  public List<ChatMessage> getMessages(final Object memoryId) {
    // computeIfPresent, not get-then-put: a put of the list read here could overwrite an update
    // another thread stored in between, silently dropping its messages.
    final Session session =
        store.computeIfPresent(memoryId, (k, s) -> new Session(s.messages(), Instant.now()));
    return session == null ? new ArrayList<>() : new ArrayList<>(session.messages());
  }

  /**
   * Atomically appends messages to the session, creating it if needed. Use this instead of {@code
   * getMessages} + {@code updateMessages}, which loses one of two concurrent appends.
   *
   * @param memoryId the session key
   * @param messages the messages to append, in order
   */
  public void append(final Object memoryId, final List<ChatMessage> messages) {
    store.compute(
        memoryId,
        (k, s) -> {
          final List<ChatMessage> next =
              s == null ? new ArrayList<>() : new ArrayList<>(s.messages());
          next.addAll(messages);
          return new Session(next, Instant.now());
        });
    trim(memoryId);
  }

  /**
   * Replaces the stored message list for the given session and resets its last-access timestamp.
   *
   * @param memoryId the session key
   * @param messages the new message list to store (a defensive copy is made)
   */
  @Override
  public void updateMessages(final Object memoryId, final List<ChatMessage> messages) {
    store.put(memoryId, new Session(new ArrayList<>(messages), Instant.now()));
    trim(memoryId);
  }

  /**
   * Removes the session and all its stored messages. No-op if the session does not exist.
   *
   * @param memoryId the session key to remove
   */
  @Override
  public void deleteMessages(final Object memoryId) {
    store.remove(memoryId);
    onRemove.accept(memoryId);
  }

  /**
   * Hears each session removed, deleted or evicted (the rolling summary goes with it).
   *
   * @param onRemove called with the session key
   */
  public void setOnRemove(final java.util.function.Consumer<Object> onRemove) {
    this.onRemove = onRemove;
  }

  /**
   * Returns the number of sessions currently held in memory (including sessions that may not yet
   * have been evicted by the background scheduler).
   *
   * @return current session count
   */
  public int activeSessionCount() {
    return store.size();
  }

  // Past the cap, drops the sessions used longest ago until the store fits again; never the one
  // just written. A scan of the map, but only when the store is over its cap.
  private void trim(final Object justWritten) {
    while (maxSessions > 0 && store.size() > maxSessions) {
      final Object oldest =
          store.entrySet().stream()
              .filter(e -> !e.getKey().equals(justWritten))
              .min(Map.Entry.comparingByValue(Comparator.comparing(Session::lastAccess)))
              .map(Map.Entry::getKey)
              .orElse(null);
      if (oldest == null) return;
      store.remove(oldest);
      onRemove.accept(oldest);
    }
  }

  private void evictExpiredSessions() {
    final Instant cutoff = Instant.now().minusSeconds(timeoutMinutes * 60);
    store
        .entrySet()
        .removeIf(
            e -> {
              final boolean idle = e.getValue().lastAccess().isBefore(cutoff);
              if (idle) onRemove.accept(e.getKey());
              return idle;
            });
  }
}
