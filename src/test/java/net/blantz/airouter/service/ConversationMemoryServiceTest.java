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
package net.blantz.airouter.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import java.util.ArrayList;
import java.util.List;
import net.blantz.airouter.memory.SessionMemoryStore;
import net.blantz.protocol.backend.ChatTurn;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

@DisplayName("ConversationMemoryService")
class ConversationMemoryServiceTest {

  private final SessionMemoryStore store = new SessionMemoryStore(30);
  private final ConversationMemoryService memory = new ConversationMemoryService(store);
  private final ConversationMemoryService noStore = new ConversationMemoryService(null);

  @Nested
  @DisplayName("useClientHistory")
  class UseClientHistory {

    @Test
    @DisplayName("replaces the session's memory with the client's turns")
    void clientHistoryReplacesMemory() {
      store.updateMessages("hist-1", List.of(UserMessage.from("stale question")));
      memory.useClientHistory(
          "hist-1",
          List.of(new ChatTurn("user", "What is JPA?"), new ChatTurn("assistant", "An ORM spec.")));
      List<ChatMessage> msgs = store.getMessages("hist-1");
      assertAll(
          () -> assertEquals(2, msgs.size()),
          () -> assertEquals("What is JPA?", ((UserMessage) msgs.get(0)).singleText()),
          () -> assertEquals("An ORM spec.", ((AiMessage) msgs.get(1)).text()));
    }

    @Test
    @DisplayName("keeps only the most recent messages")
    void clientHistoryTrimmed() {
      List<ChatTurn> turns = new ArrayList<>();
      for (int i = 0; i < ConversationMemoryService.CLIENT_HISTORY_LIMIT + 4; i++) {
        turns.add(new ChatTurn(i % 2 == 0 ? "user" : "assistant", "turn " + i));
      }
      memory.useClientHistory("hist-2", turns);
      List<ChatMessage> msgs = store.getMessages("hist-2");
      assertAll(
          () -> assertEquals(ConversationMemoryService.CLIENT_HISTORY_LIMIT, msgs.size()),
          () -> assertEquals("turn 4", ((UserMessage) msgs.get(0)).singleText()));
    }

    @Test
    @DisplayName("folds the turns it leaves out into the rolling summary, when there is one")
    @SuppressWarnings("unchecked")
    void clientHistoryFoldsTheRest() {
      final net.blantz.airouter.memory.ConversationSummaries summaries =
          org.mockito.Mockito.mock(net.blantz.airouter.memory.ConversationSummaries.class);
      final org.springframework.beans.factory.ObjectProvider<
              net.blantz.airouter.memory.ConversationSummaries>
          provider =
              org.mockito.Mockito.mock(org.springframework.beans.factory.ObjectProvider.class);
      org.mockito.Mockito.when(provider.getIfAvailable()).thenReturn(summaries);
      memory.setSummaries(provider);
      List<ChatTurn> turns = new ArrayList<>();
      for (int i = 0; i < ConversationMemoryService.CLIENT_HISTORY_LIMIT + 2; i++) {
        turns.add(new ChatTurn(i % 2 == 0 ? "user" : "assistant", "turn " + i));
      }
      memory.useClientHistory("hist-f", turns);
      verify(summaries)
          .fold("hist-f", List.of(UserMessage.from("turn 0"), AiMessage.from("turn 1")));

      // Nothing left out: nothing folded; no summaries: nothing either.
      org.mockito.Mockito.clearInvocations(summaries);
      memory.useClientHistory("hist-g", turns.subList(0, 2));
      org.mockito.Mockito.verifyNoInteractions(summaries);
      org.mockito.Mockito.when(provider.getIfAvailable()).thenReturn(null);
      memory.useClientHistory("hist-h", turns);
      assertEquals(
          ConversationMemoryService.CLIENT_HISTORY_LIMIT, store.getMessages("hist-h").size());
    }

    @Test
    @DisplayName("is a no-op without a store, session or turns")
    void clientHistoryNoOps() {
      List<ChatTurn> one = List.of(new ChatTurn("user", "hi"));
      assertAll(
          () -> assertDoesNotThrow(() -> noStore.useClientHistory("hist-3", one)),
          () -> assertDoesNotThrow(() -> memory.useClientHistory(null, one)),
          () -> assertDoesNotThrow(() -> memory.useClientHistory("hist-3", null)),
          () -> assertDoesNotThrow(() -> memory.useClientHistory("hist-3", List.of())));
      assertEquals(0, store.activeSessionCount());
    }

    @Test
    @DisplayName("an empty client history (a new conversation) clears the session")
    void emptyHistoryClearsSession() {
      memory.useClientHistory("sess-c", List.of(new ChatTurn("user", "old")));
      memory.useClientHistory("sess-c", List.of());
      assertTrue(store.getMessages("sess-c").isEmpty());
    }
  }

  @Nested
  @DisplayName("recordToMemory")
  class RecordToMemory {

    @Test
    @DisplayName("writes user+assistant messages into session store")
    void writesMessagesToStore() {
      memory.recordToMemory("what is the weather?", "It is sunny.", "rec-1");
      List<ChatMessage> msgs = store.getMessages("rec-1");
      assertEquals(2, msgs.size());
      assertEquals("what is the weather?", ((UserMessage) msgs.get(0)).singleText());
      assertEquals("It is sunny.", ((AiMessage) msgs.get(1)).text());
    }

    @Test
    @DisplayName("no-op when sessionMemoryStore is null")
    void noOpWhenStoreNull() {
      assertDoesNotThrow(() -> noStore.recordToMemory("q", "a", "rec-2"));
    }

    @Test
    @DisplayName("no-op when sessionId is null")
    void noOpWhenSessionIdNull() {
      assertDoesNotThrow(() -> memory.recordToMemory("q", "a", null));
      assertEquals(0, store.activeSessionCount());
    }
  }

  @Nested
  @DisplayName("history")
  class History {

    @Test
    @DisplayName("is empty without a store or session, else the store's messages")
    void history() {
      store.updateMessages("h", List.of(UserMessage.from("q")));
      assertAll(
          () -> assertTrue(noStore.history("h").isEmpty()),
          () -> assertTrue(memory.history(null).isEmpty()),
          () -> assertEquals(1, memory.history("h").size()));
    }
  }

  @Nested
  @DisplayName("routingText / searchText")
  class Texts {

    private static final String PREVIOUS = "Summariize his main JPA course";
    private static final String PROMPT = "Provide me a more detailed contents of the course";

    private void kesselHistory() {
      memory.useClientHistory(
          "s",
          List.of(
              new ChatTurn("user", "What is the Kessel Run?"),
              new ChatTurn("assistant", "A hyperspace route.")));
    }

    @Test
    @DisplayName("a follow-up is joined to the previous question")
    void followUpJoined() {
      kesselHistory();
      assertEquals(
          "What is the Kessel Run?\nWho is famous for completing it?",
          memory.routingText("Who is famous for completing it?", "s", false));
    }

    @Test
    @DisplayName("a signal-less continuation is joined; a prompt with a signal is not")
    void continuationJoinedOnlyWhenUnmatched() {
      memory.useClientHistory(
          "s",
          List.of(
              new ChatTurn("user", PREVIOUS), new ChatTurn("assistant", "Learn Spring Data JPA")));
      assertAll(
          () -> assertEquals(PREVIOUS + "\n" + PROMPT, memory.routingText(PROMPT, "s", true)),
          () -> assertEquals(PROMPT, memory.routingText(PROMPT, "s", false)));
    }

    @Test
    @DisplayName("a signal-less prompt naming a subject of its own is not joined")
    void newSubjectNotJoined() {
      memory.useClientHistory(
          "s",
          List.of(
              new ChatTurn("user", "What does IDIC stand for?"),
              new ChatTurn("assistant", "Infinite Diversity in Infinite Combinations.")));
      final String java28 = "Describe for me the changes in Java version 28";
      assertAll(
          () -> assertEquals(java28, memory.routingText(java28, "s", true)),
          () -> assertEquals(java28, memory.searchText(java28, "s", java28)),
          () ->
              assertEquals(
                  "What does IDIC stand for?\nHow about Vulcan?",
                  memory.routingText("How about Vulcan?", "s", true)));
    }

    @Test
    @DisplayName("without a store or session the prompt routes as typed")
    void noMemoryNoJoin() {
      assertAll(
          () ->
              assertEquals(
                  "what is its name?", noStore.routingText("what is its name?", "s", true)),
          () ->
              assertEquals(
                  "what is its name?", memory.routingText("what is its name?", null, true)));
    }

    @Test
    @DisplayName("a joined prompt searches with the previous exchange")
    void searchWithPreviousExchange() {
      memory.useClientHistory(
          "s",
          List.of(
              new ChatTurn("user", PREVIOUS), new ChatTurn("assistant", "Learn Spring Data JPA")));
      String joined = memory.routingText(PROMPT, "s", true);
      assertEquals(
          PREVIOUS + "\nLearn Spring Data JPA\n" + PROMPT, memory.searchText(PROMPT, "s", joined));
    }

    @Test
    @DisplayName("a source question is searched by its topic; anything else as typed")
    void sourceTopicOrPrompt() {
      String q = "How does Memory Alpha describe the Borg Queen?";
      assertAll(
          () -> assertEquals("the Borg Queen", memory.searchText(q, "s", q)),
          () ->
              assertEquals(
                  "What is IDIC?", memory.searchText("What is IDIC?", "s", "What is IDIC?")));
    }
  }

  @Nested
  @DisplayName("oneShot")
  class OneShot {

    @Test
    @DisplayName("runs the call on a throw-away id and deletes it afterwards")
    void deletesMemory() {
      SessionMemoryStore spyStore = spy(new SessionMemoryStore(30));
      ConversationMemoryService svc = new ConversationMemoryService(spyStore);
      String id = svc.oneShot("s5", "verify", i -> i);
      assertAll(
          () -> assertTrue(id.startsWith("s5:verify:")),
          () -> verify(spyStore).deleteMessages(startsWith("s5:verify:")));
    }

    @Test
    @DisplayName("works without a store")
    void noStore() {
      assertEquals("ok", noStore.oneShot("s", "verify", i -> "ok"));
    }
  }
}
