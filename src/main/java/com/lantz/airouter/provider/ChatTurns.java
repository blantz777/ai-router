package com.lantz.airouter.provider;

import com.lantz.airouter.memory.SessionMemoryStore;
import com.lantz.cloudchat.ChatTurn;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ChatMessageType;
import dev.langchain4j.data.message.UserMessage;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * Session history for the cloud chat providers ({@code com.lantz:cloud-chat}): reading it from
 * {@link SessionMemoryStore}, mapping it to {@link ChatTurn}s, appending to it.
 */
public final class ChatTurns {

  private ChatTurns() {}

  /**
   * Maps the user and assistant text turns of {@code history} to {@link ChatTurn}s; other message
   * types (system, tool) are skipped.
   *
   * @param history the stored turns
   * @return the turns to send
   */
  public static List<ChatTurn> of(final List<ChatMessage> history) {
    final List<ChatTurn> turns = new ArrayList<>(history.size());
    for (final ChatMessage msg : history) {
      if (msg.type() == ChatMessageType.USER) {
        turns.add(ChatTurn.user(((UserMessage) msg).singleText()));
      } else if (msg.type() == ChatMessageType.AI) {
        turns.add(ChatTurn.assistant(((AiMessage) msg).text()));
      }
    }
    return turns;
  }

  /**
   * Answers {@code prompt} with the session's history and, after a successful answer, appends the
   * new user/assistant pair to the session. With no store the call is stateless.
   *
   * @param store the session store, or {@code null}
   * @param sid the session id
   * @param prompt the user's message
   * @param call the provider call, given the prior turns
   * @return the answer
   */
  public static String withSessionHistory(
      final SessionMemoryStore store,
      final String sid,
      final String prompt,
      final Function<List<ChatTurn>, String> call) {
    final List<ChatTurn> history = store != null ? of(store.getMessages(sid)) : List.of();
    final String response = call.apply(history);
    if (store != null) {
      // Append atomically: the history read above is minutes old by now, and writing it back
      // would drop anything another request stored in the meantime.
      store.append(sid, List.of(UserMessage.from(prompt), AiMessage.from(response)));
    }
    return response;
  }
}
