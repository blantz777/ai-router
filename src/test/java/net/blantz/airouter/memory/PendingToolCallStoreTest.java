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

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.lang.reflect.Method;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("PendingToolCallStore")
class PendingToolCallStoreTest {

  private PendingToolCallStore store;
  private final ObjectMapper mapper = new ObjectMapper();

  @BeforeEach
  void setUp() {
    store = new PendingToolCallStore(10);
  }

  private ObjectNode args(String value) {
    return mapper.createObjectNode().put("body", value);
  }

  @Test
  @DisplayName("consume returns empty for a session with no pending call")
  void consumeUnknownSession() {
    assertTrue(store.consume("unknown").isEmpty());
  }

  @Test
  @DisplayName("put then consume returns the stored call")
  void putThenConsume() {
    store.put("sess-1", "add_comment_to_pending_review", args("hello"));
    Optional<PendingToolCallStore.PendingCall> result = store.consume("sess-1");
    assertAll(
        () -> assertTrue(result.isPresent()),
        () -> assertEquals("add_comment_to_pending_review", result.get().toolName()),
        () -> assertEquals("hello", result.get().args().path("body").asText()));
  }

  @Test
  @DisplayName("consume removes the entry — a second consume returns empty")
  void consumeIsOneShot() {
    store.put("sess-2", "some_tool", args("x"));
    assertTrue(store.consume("sess-2").isPresent());
    assertTrue(store.consume("sess-2").isEmpty());
  }

  @Test
  @DisplayName("put replaces an earlier unresolved call for the same session")
  void putReplacesExisting() {
    store.put("sess-3", "tool_a", args("first"));
    store.put("sess-3", "tool_b", args("second"));
    Optional<PendingToolCallStore.PendingCall> result = store.consume("sess-3");
    assertEquals("tool_b", result.orElseThrow().toolName());
  }

  @Test
  @DisplayName("consume rejects an expired entry")
  void consumeRejectsExpired() throws Exception {
    PendingToolCallStore shortStore = new PendingToolCallStore(0);
    shortStore.put("sess-old", "some_tool", args("x"));
    Thread.sleep(10); // ensure createdAt is in the past relative to a 0-minute timeout

    assertTrue(shortStore.consume("sess-old").isEmpty());
  }

  @Test
  @DisplayName("evictExpired removes entries past the timeout")
  void evictExpiredRemovesOldEntries() throws Exception {
    PendingToolCallStore shortStore = new PendingToolCallStore(0);
    shortStore.put("sess-evict", "some_tool", args("x"));
    Thread.sleep(10);

    Method evict = PendingToolCallStore.class.getDeclaredMethod("evictExpired");
    evict.setAccessible(true);
    evict.invoke(shortStore);

    assertTrue(shortStore.consume("sess-evict").isEmpty());
  }

  @Test
  @DisplayName("evictExpired keeps entries within the timeout window")
  void evictKeepsFreshEntries() throws Exception {
    store.put("sess-fresh", "some_tool", args("x"));

    Method evict = PendingToolCallStore.class.getDeclaredMethod("evictExpired");
    evict.setAccessible(true);
    evict.invoke(store); // 10-min timeout — entry should survive

    assertTrue(store.consume("sess-fresh").isPresent());
  }

  @Test
  @DisplayName("multiple distinct sessions are stored independently")
  void multipleSessionsIndependent() {
    store.put("alpha", "tool_a", args("a"));
    store.put("beta", "tool_b", args("b"));
    assertAll(
        () -> assertEquals("tool_a", store.consume("alpha").orElseThrow().toolName()),
        () -> assertEquals("tool_b", store.consume("beta").orElseThrow().toolName()));
  }

  @Test
  @DisplayName("hasPending: a fresh call waits, an expired, consumed or unknown one doesn't")
  void hasPending() throws Exception {
    store.put("sess-p", "tool", args("x"));
    PendingToolCallStore shortStore = new PendingToolCallStore(0);
    shortStore.put("sess-old", "tool", args("x"));
    Thread.sleep(10);
    assertAll(
        () -> assertTrue(store.hasPending("sess-p")),
        () -> assertFalse(store.hasPending("unknown")),
        () -> assertFalse(shortStore.hasPending("sess-old")));
    store.consume("sess-p");
    assertFalse(store.hasPending("sess-p"));
  }

  @Test
  @DisplayName("evictExpired drops expired entries from the map itself")
  void evictDropsEntries() throws Exception {
    PendingToolCallStore shortStore = new PendingToolCallStore(0);
    shortStore.put("sess-evict", "some_tool", args("x"));
    Thread.sleep(10);
    Method evict = PendingToolCallStore.class.getDeclaredMethod("evictExpired");
    evict.setAccessible(true);
    evict.invoke(shortStore);
    java.lang.reflect.Field field = PendingToolCallStore.class.getDeclaredField("store");
    field.setAccessible(true);
    assertTrue(((java.util.Map<?, ?>) field.get(shortStore)).isEmpty());
  }

  @Test
  @DisplayName("the eviction thread is a daemon")
  void daemonThread() {
    java.util.Set<Thread> before = Thread.getAllStackTraces().keySet();
    new PendingToolCallStore(10);
    java.util.List<Thread> started =
        Thread.getAllStackTraces().keySet().stream()
            .filter(t -> !before.contains(t))
            .filter(t -> t.getName().equals("pending-tool-call-eviction"))
            .toList();
    assertAll(() -> assertEquals(1, started.size()), () -> assertTrue(started.get(0).isDaemon()));
  }
}
