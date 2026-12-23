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
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.store.memory.chat.ChatMemoryStore;
import java.util.ArrayList;
import java.util.List;

/**
 * The agents' view of {@link SessionMemoryStore} with the session's rolling summary (Ai-router#21,
 * {@link ConversationSummaries}).
 *
 * <p>A read adds the summary to the system message (or puts one with only the summary first), so
 * the memory window counts its tokens and trims real turns to make room. A write takes it out
 * again, so the store holds only real messages, and hands the turns the window dropped (the oldest
 * ones the stored list had that the new list no longer starts from) to {@link
 * ConversationSummaries#fold}.
 */
final class SummarizingMemoryStore implements ChatMemoryStore {

  private final SessionMemoryStore store;
  private final ConversationSummaries summaries;

  SummarizingMemoryStore(final SessionMemoryStore store, final ConversationSummaries summaries) {
    this.store = store;
    this.summaries = summaries;
  }

  @Override
  public List<ChatMessage> getMessages(final Object memoryId) {
    final List<ChatMessage> messages = store.getMessages(memoryId);
    if (summaries.summary(memoryId).isEmpty()) return messages;
    if (!messages.isEmpty() && messages.get(0) instanceof SystemMessage system) {
      messages.set(0, SystemMessage.from(summaries.withSummary(system.text(), memoryId)));
    } else {
      messages.add(0, SystemMessage.from(summaries.withSummary(null, memoryId)));
    }
    return messages;
  }

  @Override
  public void updateMessages(final Object memoryId, final List<ChatMessage> messages) {
    final List<ChatMessage> next = new ArrayList<>(messages.size());
    for (final ChatMessage m : messages) {
      if (m instanceof SystemMessage system) {
        final String text = ConversationSummaries.withoutSummary(system.text());
        if (text != null) next.add(text.equals(system.text()) ? m : SystemMessage.from(text));
      } else {
        next.add(m);
      }
    }
    summaries.fold(memoryId, dropped(store.getMessages(memoryId), next));
    store.updateMessages(memoryId, next);
  }

  @Override
  public void deleteMessages(final Object memoryId) {
    store.deleteMessages(memoryId);
  }

  /**
   * The oldest turns of {@code before} that {@code after} no longer has: a window drops from the
   * front, so {@code after}'s turns continue some tail of {@code before}'s. System messages aside.
   */
  static List<ChatMessage> dropped(final List<ChatMessage> before, final List<ChatMessage> after) {
    final List<ChatMessage> old = turns(before);
    final List<ChatMessage> now = turns(after);
    // The first tail of old that now starts with; none (k = size) drops all of old.
    int k = 0;
    while (k < old.size() && !startsWith(now, old.subList(k, old.size()))) {
      k++;
    }
    return old.subList(0, k);
  }

  private static boolean startsWith(final List<ChatMessage> list, final List<ChatMessage> prefix) {
    return list.size() >= prefix.size() && list.subList(0, prefix.size()).equals(prefix);
  }

  private static List<ChatMessage> turns(final List<ChatMessage> messages) {
    return messages.stream().filter(m -> !(m instanceof SystemMessage)).toList();
  }
}
