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

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.UserMessage;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;
import net.blantz.airouter.config.LocalConfig;
import net.blantz.airouter.gate.BackgroundChat;
import net.blantz.airouter.gate.NodeGates;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.stereotype.Component;

/**
 * A rolling summary of the turns a conversation has lost (Ai-router#21): the older turns a memory
 * window drops, the client history beyond what memory keeps, and the turns the live fast stream
 * leaves out. The fast model writes it in the background, at {@link Priority#BACKGROUND} in the
 * fast node's gate, so no request waits for it; until it is written a request goes without it.
 *
 * <p>{@link #fold} takes the lost turns of a session. Each user or assistant turn is folded in
 * once, however often it is dropped again (an OpenAI client resends the whole conversation every
 * turn, so the same old turns fall out of the window every time). The turns of one session are
 * folded one batch at a time, in the order they arrive. A failed call forgets the batch, so the
 * next drop of those turns tries again.
 *
 * <p>{@link #withSummary} adds the summary to a system message; the agents' memory reads it that
 * way through {@link SummarizingMemoryStore}, and the fast stream adds it to its own. A session's
 * summary goes when its memory does ({@link SessionMemoryStore#setOnRemove}).
 *
 * <p>Settings ({@code memory.summary.*}): {@code enabled} (true), {@code max-words} (200), {@code
 * max-turn-chars} (2000, the most of one turn the model reads), {@code num-predict} (600).
 */
@Component
@ConditionalOnBooleanProperty(name = "memory.summary.enabled", matchIfMissing = true)
public class ConversationSummaries {

  private static final Logger log = LoggerFactory.getLogger(ConversationSummaries.class);

  /** Begins the summary in a system message. */
  public static final String MARKER =
      "Summary of the earlier conversation (those turns are no longer shown):\n";

  /** What separates the summary from the rest of a system message. */
  static final String SEPARATOR = "\n\n";

  private static final String INSTRUCTIONS =
      "You keep a short running summary of the earlier part of a conversation between a user and"
          + " an assistant, so the assistant remembers it after those turns are gone. Keep names,"
          + " facts, numbers, decisions, what the user wants and questions still open. Write plain"
          + " prose in the third person, no preamble, at most %d words.";

  /** One session's state. */
  private static final class State {
    private String summary = "";
    private final Set<Integer> folded = new HashSet<>();
    private final List<String> pending = new ArrayList<>();
    private boolean running;
  }

  private final Map<Object, State> sessions = new ConcurrentHashMap<>();
  private final BackgroundChat chat;
  private final int maxWords;
  private final int maxTurnChars;
  private final int numPredict;
  private final ExecutorService executor;

  /**
   * Creates the summaries.
   *
   * @param localConfig the fast node's URL, model and timeout
   * @param numCtx the fast model's context ({@code ollama.stream.num-ctx}: the same as the fast
   *     stream's, so the model isn't reloaded)
   * @param maxWords the summary's length ({@code memory.summary.max-words})
   * @param maxTurnChars the most of one turn the model reads ({@code
   *     memory.summary.max-turn-chars})
   * @param numPredict the answer's token cap ({@code memory.summary.num-predict})
   */
  public ConversationSummaries(
      final LocalConfig localConfig,
      @Value("${ollama.stream.num-ctx:32768}") final int numCtx,
      @Value("${memory.summary.max-words:200}") final int maxWords,
      @Value("${memory.summary.max-turn-chars:2000}") final int maxTurnChars,
      @Value("${memory.summary.num-predict:600}") final int numPredict) {
    this.chat = new BackgroundChat(localConfig, numCtx);
    this.maxWords = maxWords;
    this.maxTurnChars = maxTurnChars;
    this.numPredict = numPredict;
    this.executor =
        Executors.newSingleThreadExecutor(
            r -> {
              final Thread t = new Thread(r, "conversation-summary");
              t.setDaemon(true);
              return t;
            });
  }

  /**
   * Makes each call wait for a slot on the fast node.
   *
   * @param gates the gates
   */
  @Autowired(required = false)
  void setNodeGates(final NodeGates gates) {
    chat.setNodeGates(gates);
  }

  /**
   * Makes the store forget a session's summary with its memory.
   *
   * @param store the session store
   */
  @Autowired(required = false)
  void setSessionMemoryStore(final SessionMemoryStore store) {
    store.setOnRemove(this::forget);
  }

  /** Stops the background work. */
  @PreDestroy
  public void stop() {
    executor.shutdownNow();
  }

  /**
   * The session's summary.
   *
   * @param id the session (memory id)
   * @return the summary, empty when there is none (yet)
   */
  public String summary(final Object id) {
    final State s = id == null ? null : sessions.get(id);
    if (s == null) return "";
    synchronized (s) {
      return s.summary;
    }
  }

  /**
   * Adds the session's summary to a system message.
   *
   * @param system the system message ({@code null} or blank when there is none)
   * @param id the session
   * @return the message with the summary; {@code system} unchanged (blank for none) when there is
   *     no summary
   */
  public String withSummary(final @Nullable String system, final Object id) {
    final String summary = summary(id);
    if (summary.isEmpty()) return Objects.requireNonNullElse(system, "");
    return system == null || system.isBlank()
        ? MARKER + summary
        : system + SEPARATOR + MARKER + summary;
  }

  /**
   * Removes a summary {@link #withSummary} added.
   *
   * @param system a system message
   * @return it without the summary, {@code null} when it was only the summary
   */
  public static @Nullable String withoutSummary(final String system) {
    if (system == null) return null;
    if (system.startsWith(MARKER)) return null;
    final int at = system.indexOf(SEPARATOR + MARKER);
    return at < 0 ? system : system.substring(0, at);
  }

  /**
   * Folds turns the session has lost into its summary, in the background.
   *
   * @param id the session
   * @param lost the turns, oldest first; only user and assistant text is read, and a turn already
   *     folded is skipped
   */
  public void fold(final Object id, final List<? extends ChatMessage> lost) {
    if (id == null || lost == null || lost.isEmpty()) return;
    final State s = sessions.computeIfAbsent(id, k -> new State());
    synchronized (s) {
      for (final ChatMessage m : lost) {
        final String line = line(m);
        if (line != null && s.folded.add(line.hashCode())) s.pending.add(line);
      }
      if (s.pending.isEmpty() || s.running) return;
      s.running = true;
    }
    try {
      executor.execute(() -> drain(id, s));
    } catch (java.util.concurrent.RejectedExecutionException e) {
      synchronized (s) {
        s.running = false;
      }
    }
  }

  /**
   * Forgets a session's summary.
   *
   * @param id the session
   */
  public void forget(final Object id) {
    if (id != null) sessions.remove(id);
  }

  /** Folds the session's pending turns, one batch after another, until none are left. */
  private void drain(final Object id, final State s) {
    while (true) {
      final List<String> batch;
      final String before;
      synchronized (s) {
        if (s.pending.isEmpty() || !s.equals(sessions.get(id))) {
          s.running = false;
          return;
        }
        batch = new ArrayList<>(s.pending);
        s.pending.clear();
        before = s.summary;
      }
      String after = null;
      try {
        after = summarize(before, batch);
      } catch (IOException | RuntimeException e) {
        log.warn("Summary: session={} — {} turn(s) not folded: {}", id, batch.size(), e.toString());
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      synchronized (s) {
        if (after == null || after.isBlank()) {
          batch.forEach(line -> s.folded.remove(line.hashCode()));
        } else {
          s.summary = after.strip();
          log.info(
              "Summary: session={} folded {} turn(s) — {} chars", id, batch.size(), after.length());
        }
        if (Thread.currentThread().isInterrupted()) {
          s.running = false;
          return;
        }
      }
    }
  }

  /** One call to the fast model: the summary so far plus the lost turns. */
  String summarize(final String before, final List<String> turns)
      throws IOException, InterruptedException {
    return chat.chat(
        INSTRUCTIONS.formatted(maxWords),
        "Summary so far:\n"
            + (before.isEmpty() ? "(none)" : before)
            + "\n\nOlder turns to add to it:\n"
            + String.join("\n", turns)
            + "\n\nWrite the updated summary.",
        numPredict);
  }

  /** "User: …" or "Assistant: …", cut to {@code max-turn-chars}; {@code null} for other turns. */
  private @Nullable String line(final ChatMessage m) {
    final String who;
    final String text;
    switch (m) {
      case UserMessage u -> {
        who = "User";
        text =
            u.contents().stream()
                .filter(TextContent.class::isInstance)
                .map(c -> ((TextContent) c).text())
                .collect(Collectors.joining("\n"));
      }
      case AiMessage a -> {
        who = "Assistant";
        text = a.text();
      }
      default -> {
        return null;
      }
    }
    if (text == null || text.isBlank()) return null;
    final String t = text.strip();
    return who + ": " + (t.length() > maxTurnChars ? t.substring(0, maxTurnChars) + " …" : t);
  }
}
