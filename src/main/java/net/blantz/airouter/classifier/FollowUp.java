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
package net.blantz.airouter.classifier;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Recognises follow-ups that refer back to the previous question ("what does its symbol look
 * like?", "summarize his main JPA course") and joins them to it for routing and search.
 *
 * <p>On their own such prompts route and search badly: "who is famous for completing it?" sent to
 * web search came back with Francis Drake and steak challenges instead of Han Solo, and "what does
 * its symbol look like?" missed the RAG probe because it never names IDIC. The model answering
 * still sees the whole conversation; only the routing decisions (classifier, RAG probe, retrieval,
 * web-search query) use the joined text.
 */
public final class FollowUp {

  /**
   * {@code InvocationParameters} key carrying the knowledge-base query for an agent call when it
   * differs from the prompt (a follow-up joined to its previous question); read by the RAG
   * retrievers.
   */
  public static final String SEARCH_TEXT = "searchText";

  /**
   * {@code InvocationParameters} key set when the knowledge base was already searched for this
   * prompt and nothing survived (a RAG answer handed on to StrongAgent): retrievers then skip it.
   */
  public static final String NO_RETRIEVAL = "noRetrieval";

  /**
   * {@code InvocationParameters} key carrying a second knowledge-base query: the small model's
   * standalone rewrite of a message with history ({@code cluster.routing.condense}). Retrievers
   * search it beside {@link #SEARCH_TEXT} and keep the better-reranked chunks of both.
   */
  public static final String SEARCH_REWRITE = "searchRewrite";

  /**
   * {@code InvocationParameters} key carrying an {@link java.time.Instant}: retrievers keep only
   * chunks published since then (a news question answered from recent feed items, Ai-router#31).
   */
  public static final String PUBLISHED_SINCE = "publishedSince";

  /** Longer prompts usually restate their subject; only short ones are treated as follow-ups. */
  static final int MAX_LENGTH = 120;

  private static final Pattern REFERRING =
      Pattern.compile(
          "\\b(it|its|that|this|these|those|they|them|their|he|him|his|she|her|hers)\\b",
          Pattern.CASE_INSENSITIVE);

  // A short prompt that carries on from the last answer by its first word ("and what about 27?",
  // "how about Python?"), with no pronoun to show it.
  private static final Pattern CONTINUING =
      Pattern.compile(
          "^\\s*(and|but|or|also|then|so|how about|what about)\\b", Pattern.CASE_INSENSITIVE);

  /** Longest answer opening {@link #withPreviousExchange} adds; it stops at a sentence end. */
  static final int ANSWER_OPENING_MAX = 200;

  /** A sentence end before this many characters doesn't end the opening ("Yes. …"). */
  private static final int ANSWER_OPENING_MIN = 40;

  private static final Pattern MARKDOWN = Pattern.compile("[*#|>`_]+");
  private static final Pattern SENTENCE_END = Pattern.compile("[.!?](\\s|$)");

  /** The text LangChain4j's content injector appends to a RAG question kept in chat memory. */
  private static final String INJECTED = "\n\nAnswer using the following information:";

  /** A prompt this short ("how about Python?") follows on even when it names something new. */
  static final int NEW_SUBJECT_MIN_WORDS = 6;

  // A name: a capitalised word that doesn't start the prompt, a sentence or a clause ("Java",
  // "JPA"; not the "Now" of "Ok, Now give me more"). A bare number isn't one ("step 2").
  private static final Pattern NAME = Pattern.compile("(?<![.?!:,;]\\s)\\b([A-Z][\\w+#.-]*)");

  private FollowUp() {}

  /**
   * Returns whether a prompt that matched no routing signal starts a subject of its own rather than
   * continuing the previous question: it is at least {@value #NEW_SUBJECT_MIN_WORDS} words long and
   * names something ({@link #NAME}) the previous question doesn't. "Describe for me the changes in
   * Java version 28" after "What does IDIC stand for?" was joined to it and searched as IDIC;
   * "provide me a more detailed contents of the course" names nothing new and still continues.
   *
   * @param prompt the user prompt
   * @param history the session's messages, oldest first (may be {@code null})
   * @return {@code true} when the prompt names a subject of its own
   */
  public static boolean namesNewSubject(final String prompt, final List<ChatMessage> history) {
    if (prompt == null || history == null) return false;
    final String text = prompt.strip();
    return text.split("\\s+").length >= NEW_SUBJECT_MIN_WORDS
        && newNameBefore(text, text.length(), history);
  }

  /**
   * Whether {@code prompt} names something the previous question doesn't before position {@code
   * end}.
   */
  private static boolean newNameBefore(
      final String prompt, final int end, final List<ChatMessage> history) {
    final String previous = previousQuestion(prompt, history);
    if (previous == null) return false;
    final String before = previous.toLowerCase(Locale.ROOT);
    final Matcher name = NAME.matcher(prompt);
    while (name.find() && name.start() < end) {
      final String word = name.group(1).replaceAll("[.]+$", "");
      if (name.start() > 0
          && !"I".equals(word)
          && !word.isEmpty()
          && !Pattern.compile("\\b" + Pattern.quote(word.toLowerCase(Locale.ROOT)) + "\\b")
              .matcher(before)
              .find()) {
        return true;
      }
    }
    return false;
  }

  /**
   * Returns whether a prompt is a short follow-up: it refers back with a pronoun or "that/this", or
   * it starts by carrying on ("and what about 27?", "how about Python?").
   *
   * @param prompt the user prompt
   * @return {@code true} for a follow-up
   */
  public static boolean isFollowUp(final String prompt) {
    return prompt != null
        && !prompt.isBlank()
        && prompt.length() <= MAX_LENGTH
        && (REFERRING.matcher(prompt).find() || CONTINUING.matcher(prompt).find());
  }

  /**
   * Returns whether a prompt refers back to the conversation: {@link #isFollowUp}, unless it names
   * a new subject before its first pronoun, which then refers to that subject. "Tell me about the
   * Kessel Run and who holds its record" after "What does IDIC stand for?" was searched as IDIC;
   * "who owned it before Han?" still refers back ("it" comes first), and so does any prompt under
   * {@value #NEW_SUBJECT_MIN_WORDS} words ("Which JEPs target it?").
   *
   * @param prompt the user prompt
   * @param history the session's messages, oldest first (may be {@code null})
   * @return {@code true} when the prompt should be joined to its previous question
   */
  public static boolean refersBack(final String prompt, final List<ChatMessage> history) {
    if (!isFollowUp(prompt)) return false;
    if (CONTINUING.matcher(prompt).find() || history == null) return true;
    final String text = prompt.strip();
    // A short prompt refers back even when it names something: "Which JEPs target it?".
    if (text.split("\\s+").length < NEW_SUBJECT_MIN_WORDS) return true;
    final Matcher pronoun = REFERRING.matcher(text);
    final int first = pronoun.find() ? pronoun.start() : text.length();
    return !newNameBefore(text, first, history);
  }

  /**
   * Returns the text to route and search a prompt by: for a follow-up, the most recent earlier user
   * question in {@code history} plus the prompt; otherwise the prompt unchanged.
   *
   * @param prompt the user prompt
   * @param history the session's messages, oldest first (may be {@code null}); may already end with
   *     the current prompt, which is skipped
   * @return the routing text
   */
  public static String contextual(final String prompt, final List<ChatMessage> history) {
    return refersBack(prompt, history) ? withPrevious(prompt, history) : prompt;
  }

  /**
   * Returns the most recent earlier user question in {@code history} plus the prompt, whatever the
   * prompt's wording — for a continuation the caller recognised another way (a prompt that matched
   * no routing signal, like "provide me a more detailed contents of the course"). The prompt alone
   * when there is no earlier question.
   *
   * @param prompt the user prompt
   * @param history the session's messages, oldest first (may be {@code null})
   * @return the joined text, or the prompt
   */
  public static String withPrevious(final String prompt, final List<ChatMessage> history) {
    if (prompt == null || history == null) return prompt;
    final String previous = previousQuestion(prompt, history);
    return previous == null ? prompt : previous + "\n" + prompt;
  }

  /**
   * Like {@link #withPrevious}, but also puts the opening of the answer to that question between
   * them — for the knowledge-base search, not for routing. The answer often names what the
   * conversation is about when the question doesn't ("summarize his main JPA course" → "Baeldung
   * offers a course titled Learn Spring Data JPA…"). Measured 2026-11-07 on {@code documents_v2}:
   * "provide me a more detailed contents of the course" scored 0.58 joined to its question and 0.79
   * with the answer's opening too, while a general follow-up (boiling an egg) stayed at 0.43.
   *
   * @param prompt the user prompt
   * @param history the session's messages, oldest first (may be {@code null})
   * @return question, answer opening and prompt on separate lines; fewer parts when missing
   */
  public static String withPreviousExchange(final String prompt, final List<ChatMessage> history) {
    if (prompt == null || history == null) return prompt;
    final int at = previousQuestionIndex(prompt, history);
    if (at < 0) return prompt;
    final String question = questionText(history.get(at));
    final String answer = answerOpening(history, at);
    return question + "\n" + (answer.isEmpty() ? "" : answer + "\n") + prompt;
  }

  /** Returns the most recent user question in {@code history} other than {@code prompt}. */
  private static @Nullable String previousQuestion(
      final String prompt, final List<ChatMessage> history) {
    final int at = previousQuestionIndex(prompt, history);
    return at < 0 ? null : questionText(history.get(at));
  }

  /** Index of the most recent user question other than {@code prompt}, or -1. */
  private static int previousQuestionIndex(final String prompt, final List<ChatMessage> history) {
    int found = -1;
    for (int i = history.size() - 1; i >= 0 && found < 0; i--) {
      final String text = questionText(history.get(i));
      if (text != null && !text.isEmpty() && !text.equals(prompt.strip())) found = i;
    }
    return found;
  }

  /**
   * A user message's question, without chunks LangChain4j appended or a request to speak the
   * answer.
   *
   * @param message a session message
   * @return the question, or {@code null} for anything but a single-text user message
   */
  public static @Nullable String questionText(final ChatMessage message) {
    if (!(message instanceof UserMessage user) || !user.hasSingleText()) return null;
    String text = user.singleText();
    final int injected = text.indexOf(INJECTED);
    if (injected >= 0) text = text.substring(0, injected);
    // An earlier "… And speak the response" is no more about the subject than the current one's.
    return SpokenAsk.strip(text.strip());
  }

  /**
   * The first sentence (up to {@link #ANSWER_OPENING_MAX} characters, markdown removed) of the
   * first answer after the question at {@code at}; empty when there is none.
   */
  private static String answerOpening(final List<ChatMessage> history, final int at) {
    String text = "";
    for (int i = at + 1; i < history.size() && text.isEmpty(); i++) {
      if (history.get(i) instanceof AiMessage ai && ai.text() != null) text = ai.text();
    }
    text = MARKDOWN.matcher(text).replaceAll(" ").replaceAll("\\s+", " ").strip();
    if (text.length() > ANSWER_OPENING_MAX) text = text.substring(0, ANSWER_OPENING_MAX);
    final Matcher end = SENTENCE_END.matcher(text);
    return text.length() > ANSWER_OPENING_MIN && end.find(ANSWER_OPENING_MIN)
        ? text.substring(0, end.start() + 1)
        : text;
  }
}
