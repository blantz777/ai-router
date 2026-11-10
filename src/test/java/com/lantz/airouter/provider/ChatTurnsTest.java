package com.lantz.airouter.provider;

import static org.junit.jupiter.api.Assertions.*;

import com.lantz.airouter.memory.SessionMemoryStore;
import com.lantz.cloudchat.ChatTurn;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("ChatTurns")
class ChatTurnsTest {

  @Test
  @DisplayName("withSessionHistory reads the history, then appends the new pair")
  void withStore() {
    SessionMemoryStore store = new SessionMemoryStore(30);
    store.append("s", List.of(UserMessage.from("q1"), AiMessage.from("a1")));

    String answer =
        ChatTurns.withSessionHistory(
            store,
            "s",
            "q2",
            history -> {
              assertEquals(List.of(ChatTurn.user("q1"), ChatTurn.assistant("a1")), history);
              return "a2";
            });

    assertEquals("a2", answer);
    List<ChatMessage> stored = store.getMessages("s");
    assertEquals(4, stored.size());
    assertEquals("a2", ((AiMessage) stored.get(3)).text());
  }

  @Test
  @DisplayName("withSessionHistory without a store is stateless")
  void withoutStore() {
    assertEquals(
        "ok",
        ChatTurns.withSessionHistory(
            null,
            "s",
            "q",
            history -> {
              assertTrue(history.isEmpty());
              return "ok";
            }));
  }

  @Test
  @DisplayName("a failed call stores nothing")
  void failureStoresNothing() {
    SessionMemoryStore store = new SessionMemoryStore(30);
    assertThrows(
        IllegalStateException.class,
        () ->
            ChatTurns.withSessionHistory(
                store,
                "s",
                "q",
                history -> {
                  throw new IllegalStateException("boom");
                }));
    assertTrue(store.getMessages("s").isEmpty());
  }

  @Test
  @DisplayName("of keeps user and assistant text turns and skips the rest")
  void ofSkipsOtherTypes() {
    assertEquals(
        List.of(ChatTurn.user("q1"), ChatTurn.assistant("a1")),
        ChatTurns.of(
            List.of(UserMessage.from("q1"), SystemMessage.from("skip"), AiMessage.from("a1"))));
  }
}
