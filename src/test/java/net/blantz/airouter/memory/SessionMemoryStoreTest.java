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

import static org.junit.jupiter.api.Assertions.*;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import java.lang.reflect.Method;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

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
    assertAll(() -> assertNotNull(result), () -> assertTrue(result.isEmpty()));
  }

  @Test
  @DisplayName("updateMessages stores messages and getMessages returns them")
  void updateAndGet() {
    List<ChatMessage> messages = List.of(UserMessage.from("hello"), AiMessage.from("hi there"));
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
    store.updateMessages("session-5", List.of(UserMessage.from("second"), AiMessage.from("reply")));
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
  @DisplayName("deleting or evicting a session tells the listener")
  void onRemove() throws Exception {
    final List<Object> removed = new java.util.ArrayList<>();
    SessionMemoryStore shortStore = new SessionMemoryStore(0);
    shortStore.setOnRemove(removed::add);
    shortStore.updateMessages("a", List.of(UserMessage.from("hi")));
    shortStore.deleteMessages("a");
    shortStore.updateMessages("b", List.of(UserMessage.from("hi")));
    Thread.sleep(10);
    Method evict = SessionMemoryStore.class.getDeclaredMethod("evictExpiredSessions");
    evict.setAccessible(true);
    evict.invoke(shortStore);
    assertEquals(List.of("a", "b"), removed);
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
    store.updateMessages(
        "beta", List.of(UserMessage.from("beta msg"), AiMessage.from("beta reply")));
    assertAll(
        () -> assertEquals(1, store.getMessages("alpha").size()),
        () -> assertEquals(2, store.getMessages("beta").size()));
  }

  @Test
  @DisplayName("append creates the session when absent and appends in order when present")
  void appendCreatesAndAppends() {
    store.append("app", List.of(UserMessage.from("q1"), AiMessage.from("a1")));
    store.append("app", List.of(UserMessage.from("q2")));
    List<ChatMessage> messages = store.getMessages("app");
    assertAll(
        () -> assertEquals(3, messages.size()),
        () -> assertEquals("q1", ((UserMessage) messages.get(0)).singleText()),
        () -> assertEquals("a1", ((AiMessage) messages.get(1)).text()),
        () -> assertEquals("q2", ((UserMessage) messages.get(2)).singleText()));
  }

  @Test
  @DisplayName("concurrent appends to one session are all kept")
  void concurrentAppendsKept() throws Exception {
    List<Thread> threads = new java.util.ArrayList<>();
    for (int i = 0; i < 20; i++) {
      final int n = i;
      threads.add(
          Thread.ofVirtual().start(() -> store.append("c", List.of(UserMessage.from("m" + n)))));
    }
    for (Thread t : threads) t.join();
    assertEquals(20, store.getMessages("c").size());
  }

  @Test
  @DisplayName("evicting tells the listener only about idle sessions")
  void onRemoveOnlyIdle() throws Exception {
    final List<Object> removed = new java.util.ArrayList<>();
    store.setOnRemove(removed::add);
    store.updateMessages("fresh", List.of(UserMessage.from("hi")));
    Method evict = SessionMemoryStore.class.getDeclaredMethod("evictExpiredSessions");
    evict.setAccessible(true);
    evict.invoke(store);
    assertEquals(List.of(), removed);
  }

  @Test
  @DisplayName("the eviction thread is a daemon")
  void daemonThread() {
    java.util.Set<Thread> before = Thread.getAllStackTraces().keySet();
    new SessionMemoryStore(30);
    List<Thread> started =
        Thread.getAllStackTraces().keySet().stream()
            .filter(t -> !before.contains(t))
            .filter(t -> t.getName().equals("session-eviction"))
            .toList();
    assertAll(() -> assertEquals(1, started.size()), () -> assertTrue(started.get(0).isDaemon()));
  }

  @Test
  @DisplayName("past the cap, the session used longest ago goes and the listener hears of it")
  void capDropsLeastRecentlyUsed() throws Exception {
    final SessionMemoryStore capped = new SessionMemoryStore(30, 2);
    final List<Object> removed = new java.util.ArrayList<>();
    capped.setOnRemove(removed::add);
    capped.updateMessages("a", List.of(UserMessage.from("1")));
    Thread.sleep(5);
    capped.updateMessages("b", List.of(UserMessage.from("2")));
    assertEquals(List.of(), removed, "at the cap nothing goes");
    Thread.sleep(5);
    capped.getMessages("a"); // a is now the more recently used
    Thread.sleep(5);

    capped.append("c", List.of(UserMessage.from("3")));

    assertEquals(List.of("b"), removed);
    assertEquals(2, capped.activeSessionCount());
    assertEquals(1, capped.getMessages("a").size());
    assertEquals(1, capped.getMessages("c").size());
    assertTrue(capped.getMessages("b").isEmpty());
  }

  @Test
  @DisplayName("the session just written is never the one dropped, even with a cap of one")
  void capKeepsTheSessionJustWritten() throws Exception {
    final SessionMemoryStore capped = new SessionMemoryStore(30, 1);
    capped.updateMessages("a", List.of(UserMessage.from("1")));
    Thread.sleep(5);

    capped.updateMessages("b", List.of(UserMessage.from("2")));

    assertEquals(1, capped.activeSessionCount());
    assertEquals(1, capped.getMessages("b").size());
  }

  @Test
  @DisplayName("of sessions used at the same instant, the one just written still stays")
  void capKeepsTheSessionJustWrittenOnATie() {
    final java.time.Instant now = java.time.Instant.parse("2026-12-27T10:00:00Z");
    try (org.mockito.MockedStatic<java.time.Instant> clock =
        org.mockito.Mockito.mockStatic(
            java.time.Instant.class, org.mockito.Mockito.CALLS_REAL_METHODS)) {
      clock.when(() -> java.util.Objects.requireNonNull(java.time.Instant.now())).thenReturn(now);
      // Whichever of two sessions comes first in the store, the one written last is kept.
      for (final String[] order : new String[][] {{"a", "b"}, {"b", "a"}}) {
        final SessionMemoryStore capped = new SessionMemoryStore(30, 1);
        final List<Object> removed = new java.util.ArrayList<>();
        capped.setOnRemove(removed::add);
        capped.updateMessages(order[0], List.of(UserMessage.from("1")));

        capped.updateMessages(order[1], List.of(UserMessage.from("2")));

        assertEquals(List.of(order[0]), removed);
        assertEquals(1, capped.getMessages(order[1]).size());
      }
    }
  }

  @Test
  @DisplayName("a cap of zero is no cap, and the default is 2000")
  void noCap() {
    final SessionMemoryStore open = new SessionMemoryStore(30, 0);
    for (int i = 0; i < 5; i++) open.updateMessages("s" + i, List.of(UserMessage.from("x")));

    assertEquals(5, open.activeSessionCount());
    assertEquals(2000, SessionMemoryStore.DEFAULT_MAX_SESSIONS);
  }
}
