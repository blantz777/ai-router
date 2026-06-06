package com.lantz.airouter.memory;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("SessionMemoryStore")
class SessionMemoryStoreTest {

    private SessionMemoryStore store;

    @BeforeEach
    void setUp() {
        store = new SessionMemoryStore(30);
    }

    @Test
    @DisplayName("getMessages returns empty list for unknown session")
    void getMessagesUnknownSession() {
        List<ChatMessage> result = store.getMessages("unknown-session");
        assertNotNull(result);
        assertTrue(result.isEmpty());
    }

    @Test
    @DisplayName("updateMessages stores messages and getMessages returns them")
    void updateAndGet() {
        List<ChatMessage> messages = List.of(
                UserMessage.from("hello"),
                AiMessage.from("hi there")
        );
        store.updateMessages("session-1", messages);
        List<ChatMessage> retrieved = store.getMessages("session-1");
        assertEquals(2, retrieved.size());
    }

    @Test
    @DisplayName("getMessages returns a defensive copy — modifications do not affect store")
    void getMessagesDefensiveCopy() {
        store.updateMessages("session-2", List.of(UserMessage.from("original")));
        List<ChatMessage> copy = store.getMessages("session-2");
        copy.add(UserMessage.from("injected"));
        List<ChatMessage> secondGet = store.getMessages("session-2");
        assertEquals(1, secondGet.size());
    }

    @Test
    @DisplayName("updateMessages stores a defensive copy — caller list mutations do not affect store")
    void updateMessagesDefensiveCopy() {
        java.util.List<ChatMessage> mutable = new java.util.ArrayList<>();
        mutable.add(UserMessage.from("msg1"));
        store.updateMessages("session-3", mutable);
        mutable.add(UserMessage.from("msg2"));
        assertEquals(1, store.getMessages("session-3").size());
    }

    @Test
    @DisplayName("deleteMessages removes the session")
    void deleteMessages() {
        store.updateMessages("session-4", List.of(UserMessage.from("test")));
        store.deleteMessages("session-4");
        assertTrue(store.getMessages("session-4").isEmpty());
    }

    @Test
    @DisplayName("deleteMessages is a no-op for unknown session")
    void deleteUnknownSession() {
        assertDoesNotThrow(() -> store.deleteMessages("nonexistent"));
    }

    @Test
    @DisplayName("activeSessionCount reflects number of stored sessions")
    void activeSessionCount() {
        assertEquals(0, store.activeSessionCount());
        store.updateMessages("s1", List.of(UserMessage.from("a")));
        store.updateMessages("s2", List.of(UserMessage.from("b")));
        assertEquals(2, store.activeSessionCount());
        store.deleteMessages("s1");
        assertEquals(1, store.activeSessionCount());
    }

    @Test
    @DisplayName("updateMessages replaces existing messages for same session")
    void updateOverwrites() {
        store.updateMessages("session-5", List.of(UserMessage.from("first")));
        store.updateMessages("session-5", List.of(
                UserMessage.from("second"), AiMessage.from("reply")));
        List<ChatMessage> result = store.getMessages("session-5");
        assertEquals(2, result.size());
    }

    @Test
    @DisplayName("evictExpiredSessions removes sessions past the timeout")
    void evictExpiredSessions() throws Exception {
        // Add a session, then backdating is not possible via the API —
        // instead use a store with timeout=0 and call eviction via reflection.
        SessionMemoryStore shortStore = new SessionMemoryStore(0);
        shortStore.updateMessages("old-session", List.of(UserMessage.from("hi")));
        assertEquals(1, shortStore.activeSessionCount());

        Thread.sleep(10); // ensure lastAccess is in the past relative to cutoff

        Method evict = SessionMemoryStore.class.getDeclaredMethod("evictExpiredSessions");
        evict.setAccessible(true);
        evict.invoke(shortStore);

        assertEquals(0, shortStore.activeSessionCount());
    }

    @Test
    @DisplayName("evictExpiredSessions keeps sessions within the timeout window")
    void evictKeepsActiveSessions() throws Exception {
        store.updateMessages("active-session", List.of(UserMessage.from("recent")));
        Method evict = SessionMemoryStore.class.getDeclaredMethod("evictExpiredSessions");
        evict.setAccessible(true);
        evict.invoke(store); // 30-min timeout — session should survive
        assertEquals(1, store.activeSessionCount());
    }

    @Test
    @DisplayName("multiple distinct sessions are stored independently")
    void multipleSessionsIndependent() {
        store.updateMessages("alpha", List.of(UserMessage.from("alpha msg")));
        store.updateMessages("beta", List.of(UserMessage.from("beta msg"), AiMessage.from("beta reply")));
        assertEquals(1, store.getMessages("alpha").size());
        assertEquals(2, store.getMessages("beta").size());
    }
}
