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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

@DisplayName("SummarizingMemoryStore")
class SummarizingMemoryStoreTest {

  private final SessionMemoryStore store = new SessionMemoryStore(30);
  private final ConversationSummaries summaries = mock(ConversationSummaries.class);
  private SummarizingMemoryStore view;

  @BeforeEach
  void setUp() {
    view = new SummarizingMemoryStore(store, summaries);
    when(summaries.summary("s")).thenReturn("");
  }

  private void summaryIs(final String summary) {
    when(summaries.summary("s")).thenReturn(summary);
    when(summaries.withSummary(org.mockito.ArgumentMatchers.any(), eq("s")))
        .thenAnswer(
            inv -> {
              final String sys = inv.getArgument(0);
              return sys == null
                  ? ConversationSummaries.MARKER + summary
                  : sys + ConversationSummaries.SEPARATOR + ConversationSummaries.MARKER + summary;
            });
  }

  @Test
  @DisplayName("a read adds the summary to the system message, or puts one first")
  void readAddsSummary() {
    store.updateMessages("s", List.of(UserMessage.from("q")));
    assertEquals(List.of(UserMessage.from("q")), view.getMessages("s"));

    summaryIs("Earlier.");
    assertEquals(
        List.of(
            SystemMessage.from(ConversationSummaries.MARKER + "Earlier."), UserMessage.from("q")),
        view.getMessages("s"));

    store.updateMessages("s", List.of(SystemMessage.from("SYS"), UserMessage.from("q")));
    assertEquals(
        SystemMessage.from("SYS\n\n" + ConversationSummaries.MARKER + "Earlier."),
        view.getMessages("s").get(0));

    store.deleteMessages("s");
    assertEquals(
        List.of(SystemMessage.from(ConversationSummaries.MARKER + "Earlier.")),
        view.getMessages("s"));
  }

  @Test
  @DisplayName("a write stores only real messages and folds what the window dropped")
  @SuppressWarnings("unchecked")
  void writeStripsAndFolds() {
    summaryIs("Earlier.");
    final ChatMemory memory =
        MessageWindowChatMemory.builder().id("s").maxMessages(3).chatMemoryStore(view).build();
    memory.add(SystemMessage.from("SYS"));
    memory.add(UserMessage.from("one"));
    memory.add(AiMessage.from("uno"));
    assertEquals(
        List.of(SystemMessage.from("SYS"), UserMessage.from("one"), AiMessage.from("uno")),
        store.getMessages("s"));

    memory.add(UserMessage.from("two"));
    assertEquals(
        List.of(SystemMessage.from("SYS"), AiMessage.from("uno"), UserMessage.from("two")),
        store.getMessages("s"));
    final ArgumentCaptor<List<ChatMessage>> lost = ArgumentCaptor.forClass(List.class);
    verify(summaries, org.mockito.Mockito.atLeastOnce()).fold(eq("s"), lost.capture());
    assertTrue(lost.getAllValues().contains(List.of(UserMessage.from("one"))));
    // What the model gets carries the summary.
    assertEquals(
        SystemMessage.from("SYS\n\n" + ConversationSummaries.MARKER + "Earlier."),
        memory.messages().get(0));

    // A summary-only system message is never stored.
    view.updateMessages(
        "s",
        List.of(SystemMessage.from(ConversationSummaries.MARKER + "x"), UserMessage.from("t")));
    assertEquals(List.of(UserMessage.from("t")), store.getMessages("s"));
    verify(summaries, org.mockito.Mockito.atLeastOnce()).fold(eq("s"), anyList());

    view.deleteMessages("s");
    assertTrue(store.getMessages("s").isEmpty());
  }

  @Test
  @DisplayName("dropped: the oldest turns the new list no longer starts from")
  void dropped() {
    final ChatMessage a = UserMessage.from("a");
    final ChatMessage b = AiMessage.from("b");
    final ChatMessage c = UserMessage.from("c");
    final ChatMessage sys = SystemMessage.from("SYS");
    assertEquals(List.of(), SummarizingMemoryStore.dropped(List.of(), List.of(a)));
    assertEquals(List.of(), SummarizingMemoryStore.dropped(List.of(sys, a), List.of(sys, a, b)));
    assertEquals(
        List.of(a), SummarizingMemoryStore.dropped(List.of(sys, a, b), List.of(sys, b, c)));
    assertEquals(List.of(a, b), SummarizingMemoryStore.dropped(List.of(a, b), List.of(c)));
    assertEquals(List.of(a, b), SummarizingMemoryStore.dropped(List.of(a, b), List.of()));
  }

  @Test
  @DisplayName("a list that still starts with every old turn dropped none")
  void droppedNoneWhenSame() {
    final ChatMessage a = UserMessage.from("a");
    final ChatMessage b = AiMessage.from("b");
    assertEquals(List.of(), SummarizingMemoryStore.dropped(List.of(a, b), List.of(a, b)));
  }

  @Test
  @DisplayName("a system message without a summary is stored as it is")
  void keepsPlainSystemMessage() {
    final SystemMessage sys = SystemMessage.from("SYS");
    view.updateMessages("s", List.of(sys, UserMessage.from("q")));
    org.junit.jupiter.api.Assertions.assertSame(sys, store.getMessages("s").get(0));
  }
}
