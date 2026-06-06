package com.lantz.airouter.memory;

import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.store.memory.chat.ChatMemoryStore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * In-memory {@link ChatMemoryStore} that holds per-session chat histories with idle-eviction.
 *
 * <p>Each entry is keyed by the LangChain4j memory ID (typically a session string such as
 * {@code "openwebui:abc123"} or {@code "claude:a1b2c3d4e5f6g7h8"}) and stores the message
 * list together with the time of last access.</p>
 *
 * <p>A background daemon thread runs every 5 minutes and removes sessions that have been
 * idle for longer than {@code memory.session-timeout-minutes} (default: 30 minutes).</p>
 *
 * <p>All operations are thread-safe via {@link java.util.concurrent.ConcurrentHashMap}.</p>
 */
@Component
public class SessionMemoryStore implements ChatMemoryStore {

    private record Session(List<ChatMessage> messages, Instant lastAccess) {}

    private final Map<Object, Session> store = new ConcurrentHashMap<>();
    private final long timeoutMinutes;

    /**
     * Creates the store and starts the background eviction scheduler.
     *
     * @param timeoutMinutes idle timeout in minutes before a session is evicted
     *                       (property: {@code memory.session-timeout-minutes}, default: {@code 30})
     */
    public SessionMemoryStore(@Value("${memory.session-timeout-minutes:30}") long timeoutMinutes) {
        this.timeoutMinutes = timeoutMinutes;
        ScheduledExecutorService evictionScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "session-eviction");
            t.setDaemon(true);
            return t;
        });
        evictionScheduler.scheduleAtFixedRate(this::evictExpiredSessions, 5, 5, TimeUnit.MINUTES);
    }

    /**
     * Returns the message list for the given session, refreshing its last-access timestamp.
     * Returns an empty list if the session does not exist.
     *
     * @param memoryId the session key
     * @return a defensive copy of the stored message list, never {@code null}
     */
    @Override
    public List<ChatMessage> getMessages(Object memoryId) {
        Session session = store.get(memoryId);
        if (session == null) return new ArrayList<>();
        store.put(memoryId, new Session(session.messages(), Instant.now()));
        return new ArrayList<>(session.messages());
    }

    /**
     * Replaces the stored message list for the given session and resets its last-access timestamp.
     *
     * @param memoryId the session key
     * @param messages the new message list to store (a defensive copy is made)
     */
    @Override
    public void updateMessages(Object memoryId, List<ChatMessage> messages) {
        store.put(memoryId, new Session(new ArrayList<>(messages), Instant.now()));
    }

    /**
     * Removes the session and all its stored messages. No-op if the session does not exist.
     *
     * @param memoryId the session key to remove
     */
    @Override
    public void deleteMessages(Object memoryId) {
        store.remove(memoryId);
    }

    /**
     * Returns the number of sessions currently held in memory (including sessions that may
     * not yet have been evicted by the background scheduler).
     *
     * @return current session count
     */
    public int activeSessionCount() {
        return store.size();
    }

    private void evictExpiredSessions() {
        Instant cutoff = Instant.now().minusSeconds(timeoutMinutes * 60);
        store.entrySet().removeIf(e -> e.getValue().lastAccess().isBefore(cutoff));
    }
}
