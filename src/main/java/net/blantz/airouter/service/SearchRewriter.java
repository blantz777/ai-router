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
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;
import net.blantz.airouter.classifier.FollowUp;
import net.blantz.airouter.classifier.SearchAliases;
import net.blantz.airouter.config.LocalConfig;
import net.blantz.airouter.gate.BackgroundChat;
import net.blantz.airouter.gate.NodeGates;
import net.blantz.airouter.gate.Priority;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.stereotype.Component;

/**
 * A second knowledge-base query for a message with history (Ai-router#28): the fast model rewrites
 * the latest message, with the last few exchanges, into one standalone search query. It is only a
 * second search lane: the rules keep deciding the route and whether to search, the rules' own
 * search text is always searched too, and the model answering sees what the user typed. Measured on
 * the 20-case follow-up eval (2026-11-26, {@code docs/followup-research}): rules alone 15/20, rules
 * plus this rewrite 17/20 at a median 0.18 s.
 *
 * <p>Guarded like any other input, the other harnesses' issue trackers being mostly about missing
 * guards: one plain line, not much longer than the message, no "Search query:" style prefix, no
 * refusal, no empty answer; {@code NONE} (the model's "no lookup needed") is no second lane, not a
 * veto. {@code cluster.routing.condense.enabled=true} turns it on (off by default).
 */
@Component
@ConditionalOnBooleanProperty(name = "cluster.routing.condense.enabled")
public class SearchRewriter {

  private static final Logger log = LoggerFactory.getLogger(SearchRewriter.class);

  /** The instructions; the same as the measured prompt in {@code rewrite.py}. */
  static final String SYSTEM =
      """
      You turn the user's latest chat message into one standalone search query for a document \
      search.
      Rules:
      - Use the earlier conversation only to resolve what the latest message refers to (pronouns \
      like it/he/they, "the course", "and 27?"). If the latest message starts a new subject, \
      ignore the earlier conversation.
      - Drop instructions about how to answer (read it aloud, speak the response, be brief, \
      format as a table).
      - Write the query with the full names and terms technical documentation uses for the \
      subject.
      - If the message needs no document lookup (thanks, greetings, weather, writing or changing \
      code, a task to perform), output exactly NONE.
      Output only the query or NONE: no quotes, no explanation.""";

  /** How many earlier exchanges the model reads. */
  static final int EXCHANGES = 3;

  /** How much of an earlier answer the model reads. */
  static final int ANSWER_CHARS = 300;

  /** A rewrite may be this many times the message's length (or {@link #MIN_CAP} characters). */
  static final int LENGTH_FACTOR = 3;

  /** The shortest length cap: "And 27?" may become "new features of JDK 27". */
  static final int MIN_CAP = 120;

  private static final Pattern SOURCES = Pattern.compile("(?s)\\*\\*Sources:\\*\\*.*");
  // A list marker ("- ", "* ", "1. ") before the line, not a leading number ("2026 …").
  private static final Pattern MARKER = Pattern.compile("^(?:[-*>#]+|\\d+[.)])\\s+");
  private static final Pattern QUOTES = Pattern.compile("^[\"'`]+|[\"'`]+$");
  private static final Pattern PREFIX =
      Pattern.compile(
          "^(?i)(?:(?:search |standalone )?query\\s*:|search for\\s*:|document search(?: for)?\\b"
              + "|here(?: is|'s| are)\\b|sure[,.!]|i can(?:no|')?t\\b|i'm sorry\\b|sorry[,.]"
              + "|as an ai\\b).*");

  /** The model call: system and user message in, the answer out. */
  @FunctionalInterface
  interface Model {
    String ask(String system, String user) throws Exception;
  }

  private final Model model;
  private final long timeoutMs;
  private final ExecutorService executor;
  private final @Nullable BackgroundChat chat;

  /**
   * Creates the rewriter on the fast model.
   *
   * @param localConfig the fast node's URL and model
   * @param numCtx the fast model's context (the fast stream's, so the model isn't reloaded)
   * @param timeout how long a search waits for the rewrite ({@code
   *     cluster.routing.condense.timeout})
   * @param numPredict the rewrite's token cap ({@code cluster.routing.condense.num-predict})
   */
  @Autowired
  public SearchRewriter(
      final LocalConfig localConfig,
      @Value("${ollama.stream.num-ctx:32768}") final int numCtx,
      @Value("${cluster.routing.condense.timeout:PT1S}") final Duration timeout,
      @Value("${cluster.routing.condense.num-predict:60}") final int numPredict) {
    this.chat =
        new BackgroundChat(
            localConfig.getDefaultModelUrl(),
            localConfig.getDefaultModelName(),
            numCtx,
            Duration.ofMillis(Math.max(5_000, timeout.toMillis() * 5)));
    this.model = (system, user) -> chat.ask(system, user, numPredict, Priority.INTERACTIVE, 0);
    this.timeoutMs = timeout.toMillis();
    this.executor = executor();
  }

  /** Creates the rewriter on a given model (for tests). */
  SearchRewriter(final Model model, final long timeoutMs) {
    this.chat = null;
    this.model = model;
    this.timeoutMs = timeoutMs;
    this.executor = executor();
  }

  private static ExecutorService executor() {
    return Executors.newFixedThreadPool(
        4,
        r -> {
          final Thread t = new Thread(r, "search-rewrite");
          t.setDaemon(true);
          return t;
        });
  }

  /**
   * Makes each call wait for a slot on the fast node, at {@code interactive}: a request waits on
   * it.
   *
   * @param gates the gates
   */
  @Autowired(required = false)
  void setNodeGates(final NodeGates gates) {
    if (chat != null) chat.setNodeGates(gates);
  }

  /**
   * Returns the rewrite of a message, not yet started.
   *
   * @param typed what the user typed (no attached code, no request to speak the answer)
   * @param history the session's messages, oldest first; may already end with this message
   * @return the rewrite, or {@link SearchRewrite#NONE} without an earlier question
   */
  public SearchRewrite rewrite(final String typed, final List<ChatMessage> history) {
    final String conversation = transcript(typed, history);
    if (conversation.isEmpty()) return SearchRewrite.NONE;
    final String user = "Conversation so far:\n" + conversation + "\n\nLatest message: " + typed;
    return new SearchRewrite(
        () -> CompletableFuture.supplyAsync(() -> call(typed, user), executor),
        timeoutMs,
        System::currentTimeMillis);
  }

  private @Nullable String call(final String typed, final String user) {
    final long start = System.nanoTime();
    try {
      final String raw = model.ask(SYSTEM, user);
      final String query = SearchAliases.expand(accept(raw, typed));
      log.info(
          "Rewrite: '{}' → {} ({} ms)",
          typed,
          query == null ? "none (" + firstLine(raw) + ")" : "'" + query + "'",
          (System.nanoTime() - start) / 1_000_000);
      return query;
    } catch (Exception e) {
      log.info("Rewrite: failed ({}); searching the rules' text alone", e.toString());
      return null;
    }
  }

  /**
   * The last {@link #EXCHANGES} exchanges before the message, one "User:" or "Assistant:" line
   * each: questions without injected chunks or a request to speak, answers clipped to {@link
   * #ANSWER_CHARS} without their Sources line.
   *
   * @param typed the message (a trailing copy of it in the history is skipped)
   * @param history the session's messages, oldest first (may be {@code null})
   * @return the transcript, empty when no earlier user question is in it
   */
  static String transcript(final String typed, final List<ChatMessage> history) {
    if (history == null || history.isEmpty()) return "";
    int end = history.size();
    final String last = FollowUp.questionText(history.get(end - 1));
    if (last != null && last.equals(typed.strip())) end--;
    final List<String> lines = new ArrayList<>();
    int questions = 0;
    for (int i = end - 1; i >= 0 && questions < EXCHANGES; i--) {
      final ChatMessage message = history.get(i);
      final String question = FollowUp.questionText(message);
      if (question != null && !question.isEmpty()) {
        lines.add(0, "User: " + question);
        questions++;
      } else if (message instanceof AiMessage ai && ai.text() != null) {
        String text = SOURCES.matcher(ai.text()).replaceAll("").strip();
        if (text.length() > ANSWER_CHARS) text = text.substring(0, ANSWER_CHARS);
        if (!text.isEmpty()) lines.add(0, "Assistant: " + text);
      }
    }
    return questions == 0 ? "" : String.join("\n", lines);
  }

  /**
   * The model's answer as a query, or {@code null} when it isn't one: {@code NONE}, empty, a prefix
   * or refusal, too long, or the message itself again.
   *
   * @param raw the model's answer
   * @param typed the message
   * @return the query, or {@code null}
   */
  static @Nullable String accept(final String raw, final String typed) {
    final String unmarked = MARKER.matcher(firstLine(raw)).replaceFirst("");
    final String line = QUOTES.matcher(unmarked).replaceAll("").strip();
    if (line.isEmpty() || "NONE".equals(line.toUpperCase(Locale.ROOT).replaceAll("[.!]+$", ""))) {
      return null;
    }
    if (PREFIX.matcher(line).matches()) return null;
    if (line.length() > Math.max(MIN_CAP, LENGTH_FACTOR * typed.strip().length())) return null;
    return line.equalsIgnoreCase(typed.strip()) ? null : line;
  }

  private static String firstLine(final String raw) {
    if (raw == null) return "";
    for (final String line : raw.split("\\R")) {
      if (!line.isBlank()) return line.strip();
    }
    return "";
  }
}
