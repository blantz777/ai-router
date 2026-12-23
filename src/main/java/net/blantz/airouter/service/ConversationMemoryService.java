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

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;
import net.blantz.airouter.classifier.FollowUp;
import net.blantz.airouter.classifier.PromptClassifier;
import net.blantz.airouter.memory.SessionMemoryStore;
import net.blantz.protocol.backend.ChatTurn;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * The session's conversation memory as routing sees it: loading the client's history, recording
 * tool exchanges, the follow-up-aware routing and search text (see {@link FollowUp}), and one-shot
 * memory ids for verifier calls.
 *
 * <p>All agents share one {@link SessionMemoryStore} history per session. Without a store (it is
 * optional) every operation is a no-op and every text is the prompt as typed.
 */
@Component
public class ConversationMemoryService {

  private static final Logger log = LoggerFactory.getLogger(ConversationMemoryService.class);

  /** Most recent client messages {@link #useClientHistory} keeps (20 exchanges). */
  static final int CLIENT_HISTORY_LIMIT = 40;

  private final @Nullable SessionMemoryStore sessionMemoryStore;

  /** The rolling summary of lost turns; none until Spring sets it (or when it is off). */
  private org.springframework.beans.factory.ObjectProvider<
          net.blantz.airouter.memory.ConversationSummaries>
      summaries;

  /**
   * Folds the client history memory leaves out into the session's rolling summary.
   *
   * @param summaries the summaries, if any
   */
  @org.springframework.beans.factory.annotation.Autowired
  void setSummaries(
      final org.springframework.beans.factory.ObjectProvider<
              net.blantz.airouter.memory.ConversationSummaries>
          summaries) {
    this.summaries = summaries;
  }

  /**
   * Creates the service.
   *
   * @param sessionMemoryStore the shared session memory, or {@code null} when none is configured
   */
  public ConversationMemoryService(@Nullable final SessionMemoryStore sessionMemoryStore) {
    this.sessionMemoryStore = sessionMemoryStore;
  }

  /**
   * Replaces the session's chat memory with the turns the client sent. All agents share one memory
   * per session, so RAG, brainiac and the other routes then answer with the same conversation the
   * live fast stream sees. Before 2026-11-07 a turn answered by the fast stream never reached any
   * agent's memory, so a brainiac follow-up asked "whose JPA course?". The client's copy is the
   * full record, so it replaces whatever the session held (including RAG questions stored with
   * their retrieved chunks attached). Only the most recent {@link #CLIENT_HISTORY_LIMIT} messages
   * are kept, and the older ones are folded into the session's rolling summary ({@link
   * net.blantz.airouter.memory.ConversationSummaries}); an empty list (a new conversation) clears
   * the session.
   *
   * @param sessionId the session (no-op when {@code null})
   * @param turns the client's earlier turns, oldest first (no-op when {@code null})
   */
  public void useClientHistory(final String sessionId, final List<ChatTurn> turns) {
    if (sessionMemoryStore == null || sessionId == null || turns == null) return;
    if (turns.isEmpty()) {
      // A new conversation: drop whatever an earlier one that opened the same way left behind.
      sessionMemoryStore.deleteMessages(sessionId);
      log.info("Memory: new conversation — cleared session={}", sessionId);
      return;
    }
    final List<ChatMessage> all = new ArrayList<>(turns.size());
    for (final ChatTurn turn : turns) {
      all.add(
          "assistant".equals(turn.role())
              ? AiMessage.from(turn.text())
              : UserMessage.from(turn.text()));
    }
    final int from = Math.max(0, all.size() - CLIENT_HISTORY_LIMIT);
    final List<ChatMessage> messages = new ArrayList<>(all.subList(from, all.size()));
    final var s = summaries == null ? null : summaries.getIfAvailable();
    if (from > 0 && s != null) s.fold(sessionId, all.subList(0, from));
    sessionMemoryStore.updateMessages(sessionId, messages);
    log.info("Memory: loaded {} client turn(s) into session={}", messages.size(), sessionId);
  }

  /**
   * Appends a user/assistant exchange answered without an agent (a tool result) to the session.
   *
   * @param userMessage the user's prompt
   * @param assistantMessage the answer
   * @param sessionId the session (no-op when {@code null})
   */
  public void recordToMemory(
      final String userMessage, final String assistantMessage, final String sessionId) {
    if (sessionMemoryStore == null || sessionId == null) return;
    sessionMemoryStore.append(
        sessionId, List.of(UserMessage.from(userMessage), AiMessage.from(assistantMessage)));
    log.info("Memory: recorded tool exchange to session={}", sessionId);
  }

  /**
   * Returns the session's history, empty without a store or session.
   *
   * @param sessionId the session (may be {@code null})
   * @return the session's messages, oldest first
   */
  public List<ChatMessage> history(final String sessionId) {
    if (sessionMemoryStore == null || sessionId == null) return List.of();
    return sessionMemoryStore.getMessages(sessionId);
  }

  /**
   * Returns the text to route a prompt by: a follow-up joined to the session's previous question
   * (see {@link FollowUp}), anything else unchanged. In a conversation, a prompt that matches no
   * routing signal is usually a continuation too, so it is joined as well, unless it names a
   * subject of its own ({@link FollowUp#namesNewSubject}).
   *
   * @param prompt the user prompt
   * @param sessionId the session (the prompt is returned as is when {@code null})
   * @param promptUnmatched whether the prompt alone matches no routing signal ({@link
   *     PromptClassifier#isFallback})
   * @return the routing text
   */
  public String routingText(
      final String prompt, final String sessionId, final boolean promptUnmatched) {
    if (sessionMemoryStore == null || sessionId == null) return prompt;
    final List<ChatMessage> history = sessionMemoryStore.getMessages(sessionId);
    if (FollowUp.refersBack(prompt, history)) return FollowUp.withPrevious(prompt, history);
    return promptUnmatched && !FollowUp.namesNewSubject(prompt, history)
        ? FollowUp.withPrevious(prompt, history)
        : prompt;
  }

  /**
   * The knowledge-base query for a prompt: for a follow-up or continuation, its previous question
   * plus the opening of the answer to it (which often names the subject) plus the prompt; for "what
   * does &lt;source&gt; say about &lt;topic&gt;", just the topic; anything else unchanged. Routing
   * keeps using {@link #routingText}, without the answer, so wording in an answer can't pick the
   * route.
   *
   * @param prompt the user prompt
   * @param sessionId the session
   * @param routingText the prompt's {@link #routingText}
   * @return the search text
   */
  public String searchText(final String prompt, final String sessionId, final String routingText) {
    if (!routingText.equals(prompt)) {
      return FollowUp.withPreviousExchange(prompt, history(sessionId));
    }
    final String topic = PromptClassifier.sourceTopic(prompt);
    return topic != null ? topic : prompt;
  }

  /**
   * Runs a single verifier call on a throw-away memory id and deletes it afterwards, so each
   * verification starts clean instead of accumulating every earlier verification in the session.
   *
   * @param sessionId the session the call belongs to
   * @param purpose a label for the memory id ({@code verify}, {@code correct})
   * @param call the call, given the throw-away memory id
   * @return the call's result
   */
  public String oneShot(
      final String sessionId, final String purpose, final Function<String, String> call) {
    final String id = sessionId + ":" + purpose + ":" + UUID.randomUUID();
    try {
      return call.apply(id);
    } finally {
      if (sessionMemoryStore != null) sessionMemoryStore.deleteMessages(id);
    }
  }
}
