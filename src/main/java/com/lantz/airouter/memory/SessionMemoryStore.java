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

@Component
public class SessionMemoryStore implements ChatMemoryStore {

    private record Session(List<ChatMessage> messages, Instant lastAccess) {}

    private final Map<Object, Session> store = new ConcurrentHashMap<>();
    private final long timeoutMinutes;

    public SessionMemoryStore(@Value("${memory.session-timeout-minutes:30}") long timeoutMinutes) {
        this.timeoutMinutes = timeoutMinutes;
        ScheduledExecutorService evictionScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "session-eviction");
            t.setDaemon(true);
            return t;
        });
        evictionScheduler.scheduleAtFixedRate(this::evictExpiredSessions, 5, 5, TimeUnit.MINUTES);
    }

    @Override
    public List<ChatMessage> getMessages(Object memoryId) {
        Session session = store.get(memoryId);
        if (session == null) return new ArrayList<>();
        store.put(memoryId, new Session(session.messages(), Instant.now()));
        return new ArrayList<>(session.messages());
    }

    @Override
    public void updateMessages(Object memoryId, List<ChatMessage> messages) {
        store.put(memoryId, new Session(new ArrayList<>(messages), Instant.now()));
    }

    @Override
    public void deleteMessages(Object memoryId) {
        store.remove(memoryId);
    }

    public int activeSessionCount() {
        return store.size();
    }

    private void evictExpiredSessions() {
        Instant cutoff = Instant.now().minusSeconds(timeoutMinutes * 60);
        store.entrySet().removeIf(e -> e.getValue().lastAccess().isBefore(cutoff));
    }
}
