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

import java.util.Locale;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Classifies an incoming prompt into a routing category without an LLM call.
 *
 * <p>Uses ordered heuristic rules. The vast majority of prompts are unambiguous (a prompt
 * containing "write a unit test for" is clearly {@code code}; "paint a sunset" is clearly {@code
 * fast}). The heuristics cover these obvious cases with zero latency. A plain factual question
 * ("what does IDIC stand for?") is {@code probe}: whether it is about the knowledge base can't be
 * told from its wording, so the caller asks the vector store. Ambiguous prompts that match no rule
 * fall back to {@code brainiac} — a deliberate conservative default that routes to the most capable
 * available model rather than the cheapest.
 *
 * <h2>Categories</h2>
 *
 * <ul>
 *   <li>{@code fast} — simple conversational, factual lookups, creative, image generation
 *   <li>{@code brainiac} — complex reasoning, analysis, architecture discussion, comparison
 *   <li>{@code code} — programming, debugging, refactoring, code generation
 *   <li>{@code plan} — software design, task decomposition, implementation planning
 *   <li>{@code review} — code review, critique, verification of existing code
 *   <li>{@code rag} — document search, knowledge-base questions
 *   <li>{@code probe} — a factual question that may or may not be about the knowledge base; the
 *       caller resolves it to {@code rag} or {@code fast} with a quick vector-store lookup (see
 *       {@link net.blantz.airouter.rag.RagProbe})
 * </ul>
 *
 * <h2>Routing precedence</h2>
 *
 * The classifier is only consulted when the client sends {@code auto} as the model hint. Explicit
 * model names and short role aliases (e.g. {@code coder}, {@code planner}) bypass it entirely via
 * {@link net.blantz.airouter.service.RouteResolver#SHORT_ALIASES}.
 */
@Component
public class PromptClassifier {

  /** Required by Spring. */
  public PromptClassifier() {}

  private static final Logger log = LoggerFactory.getLogger(PromptClassifier.class);

  // ── Code signals ──────────────────────────────────────────────────────────

  private static final String[] CODE_STRONG = {
    "write a function",
    "write a method",
    "write a class",
    "implement a",
    "implement this",
    "fix this bug",
    "fix the bug",
    "debug this",
    "refactor this",
    "refactor the",
    "add error handling",
    "unit test",
    "write tests",
    "write a test",
    "generate code",
    "code this",
    "convert this to",
    "translate this to",
    "write a script",
    "write a program",
    "write a query",
    "sql query",
    "regex for",
    "regular expression"
  };

  // ── Plan signals ──────────────────────────────────────────────────────────

  private static final String[] PLAN_STRONG = {
    "design a",
    "design the",
    "architect",
    "implementation plan",
    "how should i implement",
    "how should we implement",
    "break this down",
    "break down the",
    "step by step plan",
    "steps to implement",
    "steps to build",
    "system design",
    "api design",
    "database schema",
    "design a data model",
    "data model for",
    "class diagram",
    "sequence diagram"
  };

  // ── Review signals ────────────────────────────────────────────────────────

  private static final String[] REVIEW_STRONG = {
    // "what's wrong with" only about code: "what's wrong with my sourdough starter?" isn't a
    // review.
    "review this code",
    "review the code",
    "critique this",
    "what's wrong with this code",
    "what's wrong with my code",
    "whats wrong with this code",
    "whats wrong with my code",
    "what's wrong with this function",
    "what's wrong with this method",
    "find bugs",
    "find issues",
    "check this code",
    "code review",
    "security review",
    "is this code correct",
    "analyse this code",
    "analyze this code"
  };

  // ── RAG signals ───────────────────────────────────────────────────────────

  private static final String[] RAG_SIGNALS = {
    "according to", "what does the document", "what does the doc",
    "search the documents", "find in the documents", "look up in",
    "based on the document", "from the knowledge base", "in the knowledge base"
  };

  /**
   * "What does Baeldung say about JPA?", "how does Memory Alpha describe the Borg?": asking what a
   * source says is a knowledge-base question even when the wording sits far from the stored text
   * (that Baeldung question scored 0.42 on the RAG probe, and the fast model invented "formerly
   * Codewars"). When the knowledge base doesn't cover the source, RAG says so instead of guessing.
   */
  private static final Pattern SOURCE_SAYS =
      Pattern.compile(
          "\\b(?:what|how)\\s+(?:does|do|did)\\s+.{1,60}?\\s+"
              + "(?:say|says|write|writes|describe|explain|recommend|cover)\\b"
              + "\\s*(?:about|on|regarding|of)?\\s*(.*)",
          Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

  /**
   * Returns what a "what does &lt;source&gt; say about &lt;topic&gt;" question asks about ("the
   * Borg Queen", "JPA"), or {@code null} for any other prompt. The knowledge base is searched with
   * the topic alone: measured 2026-11-07, "How does Memory Alpha describe the Borg Queen?" kept 0
   * of 20 chunks through the reranker and "the Borg Queen" kept 6 (top 0.99).
   *
   * @param prompt the user prompt
   * @return the topic, or {@code null}
   */
  public static @Nullable String sourceTopic(final String prompt) {
    if (prompt == null) return null;
    final java.util.regex.Matcher m = SOURCE_SAYS.matcher(prompt);
    if (!m.find()) return null;
    final String topic = m.group(1).replaceAll("[?.!\\s]+$", "").strip();
    return topic.isEmpty() ? null : topic;
  }

  // ── Strong (complex general) signals ─────────────────────────────────────

  private static final String[] STRONG_SIGNALS = {
    "explain the difference between",
    "compare and contrast",
    "trade-off",
    "tradeoff",
    "pros and cons",
    "advantages and disadvantages",
    "analyse",
    "analyze",
    "what are the implications",
    "deep dive",
    "in detail",
    "thoroughly",
    "comprehensive",
    "elaborate on",
    "walk me through",
    "explain in depth",
    "what is the best approach",
    "which approach",
    "which is better",
    "evaluate",
    "assessment",
    "recommendation",
    "should i use",
    "should we use"
  };

  // ── Fast (image) signals — checked last to avoid early exit ───────────────

  private static final String[] IMAGE_SIGNALS = {
    "generate an image",
    "generate a picture",
    "draw ",
    "create an image",
    "create a picture",
    "make an image",
    "make a picture",
    // Not "paint " alone: "I want to paint my fence" is a question, not an image request.
    "paint a ",
    "paint an ",
    "paint me "
  };

  // ── Factual-question signals → probe ──────────────────────────────────────

  private static final String[] QUESTION_SIGNALS = {
    "what is ",
    "what are ",
    "who is ",
    "who was ",
    "when did ",
    "when was ",
    "where is ",
    "where was ",
    "how do i ",
    "how do you ",
    "what does "
  };

  /**
   * Leading words that make a longer prompt a factual question ("who designed the warp core?").
   * "why" and "explain" are left out: past 30 characters those usually ask for reasoning, which
   * {@code brainiac} handles better than the fast model a probe miss falls back to.
   */
  private static final String[] FACTUAL_STARTS = {
    "what ", "what's ", "who ", "who's ", "when ", "where ", "which ", "how ", "define "
  };

  /** Leading words that make a short prompt a question even without a trailing "?". */
  private static final String[] QUESTION_STARTS = {
    "what ",
    "what's ",
    "who ",
    "who's ",
    "when ",
    "where ",
    "why ",
    "how ",
    "which ",
    "define ",
    "explain "
  };

  /**
   * Classifies a prompt into a routing category using heuristic rules.
   *
   * <p>Evaluation order: short → code → plan → review → rag → brainiac → image (fast) → question
   * (probe) → brainiac (default). A short prompt is {@code probe} when it is a question and {@code
   * fast} otherwise. Strong is the fallback for ambiguous prompts.
   *
   * @param prompt the user prompt (should already be stripped of system-reminder noise)
   * @return one of {@code fast}, {@code brainiac}, {@code code}, {@code plan}, {@code review},
   *     {@code rag}, {@code probe}
   */
  public String classify(final String prompt) {
    return announce(decide(prompt)).category();
  }

  /**
   * Logs a decision {@link #decide} made, as {@link #classify} does, and returns it. Lets a caller
   * that already decided a prompt (to check {@link Decision#fallback()}) classify it without
   * deciding it again.
   *
   * @param decision a decision from {@link #decide}
   * @return {@code decision}
   */
  public Decision announce(final Decision decision) {
    log.info("PromptClassifier: {} → {}", decision.reason(), decision.category());
    return decision;
  }

  /**
   * Returns whether {@link #classify} sends this prompt to {@code brainiac} only by default — it
   * matched no signal at all. In a conversation such a prompt is usually a continuation ("provide
   * me a more detailed contents of the course"), which the caller can route with the previous
   * question instead.
   *
   * @param prompt the user prompt
   * @return {@code true} when no rule matched
   */
  public boolean isFallback(final String prompt) {
    return decide(prompt).fallback();
  }

  /**
   * A routing category, why it was chosen (for the log), and whether no rule matched.
   *
   * @param category one of the categories {@link #classify} returns
   * @param reason why the category was chosen, for the log
   * @param fallback {@code true} when no rule matched (see {@link #isFallback})
   */
  public record Decision(String category, String reason, boolean fallback) {
    Decision(final String category, final String reason) {
      this(category, reason, false);
    }
  }

  /**
   * Decides a prompt's route without logging it: {@link #classify} is this plus the log line, and
   * {@link #isFallback} is this decision's {@link Decision#fallback()}.
   *
   * @param prompt the user prompt
   * @return the decision
   */
  public Decision decide(final String prompt) {
    if (prompt == null || prompt.isBlank()) return new Decision("fast", "blank prompt");

    final String lower = prompt.toLowerCase(Locale.ROOT);
    final int len = prompt.length();

    // ── Very short prompts: conversational, or a quick factual question ───
    if (len < 30) {
      return isQuestion(lower) && !containsAny(lower, IMAGE_SIGNALS)
          ? new Decision("probe", "short question (" + len + " chars)")
          : new Decision("fast", "short prompt (" + len + " chars)");
    }
    if (containsAny(lower, CODE_STRONG) || hasCodeBlock(prompt)) {
      return new Decision("code", "code signal");
    }
    if (containsAny(lower, PLAN_STRONG)) return new Decision("plan", "plan signal");
    if (containsAny(lower, REVIEW_STRONG) || wrongWithCode(lower)) {
      return new Decision("review", "review signal");
    }
    if (containsAny(lower, RAG_SIGNALS)) return new Decision("rag", "rag signal");
    if (SOURCE_SAYS.matcher(lower).find()) return new Decision("rag", "source-says signal");
    if (containsAny(lower, STRONG_SIGNALS) || len > 300) {
      return new Decision("brainiac", "brainiac signal (len=" + len + ")");
    }
    if (containsAny(lower, IMAGE_SIGNALS)) return new Decision("fast", "image signal");
    if (containsAny(lower, QUESTION_SIGNALS) || startsWithAny(lower, FACTUAL_STARTS)) {
      return new Decision("probe", "question signal");
    }
    // ── Default: strong (conservative — unknown prompts get the better model) ──
    return new Decision("brainiac", "no signal matched (len=" + len + ") (default)", true);
  }

  // ── Private helpers ───────────────────────────────────────────────────────

  private static boolean containsAny(final String lower, final String... signals) {
    for (final String signal : signals) {
      if (WORDS.computeIfAbsent(signal, PromptClassifier::wordPattern).matcher(lower).find()) {
        return true;
      }
    }
    return false;
  }

  // Signals match as whole words, not inside one: "architect" isn't in "the architecture of the
  // Enterprise-D", "implement a" isn't in "implement all".
  private static final java.util.Map<String, Pattern> WORDS =
      new java.util.concurrent.ConcurrentHashMap<>();

  private static Pattern wordPattern(final String signal) {
    final String head = Character.isLetterOrDigit(signal.charAt(0)) ? "(?<![\\p{L}\\p{N}])" : "";
    final String tail =
        Character.isLetterOrDigit(signal.charAt(signal.length() - 1)) ? "(?![\\p{L}\\p{N}])" : "";
    return Pattern.compile(head + Pattern.quote(signal) + tail);
  }

  // "What's wrong with …" is a review when it is about code ("the locking in this routine"), not
  // "what's wrong with my sourdough starter?".
  private static final String[] WRONG_WITH = {"what's wrong with", "whats wrong with"};
  private static final String[] CODE_WORDS = {
    "code",
    "function",
    "method",
    "routine",
    "loop",
    "class",
    "query",
    "script",
    "regex",
    "config",
    "configuration",
    "bug",
    "exception",
    "stack trace",
    "compile",
    "sql",
    "variable",
    "locking",
    "thread",
    "test",
    "build",
    "deploy",
    "api",
    "endpoint",
    "dockerfile",
    "yaml",
    "json"
  };

  private static boolean wrongWithCode(final String lower) {
    return containsAny(lower, WRONG_WITH) && containsAny(lower, CODE_WORDS);
  }

  /** Returns true if the lower-cased prompt ends with "?" or starts with a question word. */
  private static boolean isQuestion(final String lower) {
    return lower.strip().endsWith("?") || startsWithAny(lower, QUESTION_STARTS);
  }

  /** Returns true if the lower-cased prompt, leading whitespace removed, starts with any word. */
  private static boolean startsWithAny(final String lower, final String... starts) {
    final String trimmed = lower.strip();
    for (final String start : starts) {
      if (trimmed.startsWith(start)) return true;
    }
    return false;
  }

  /** Returns true if the prompt contains a fenced code block (``` or ~~~). */
  private static boolean hasCodeBlock(final String prompt) {
    return prompt.contains("```") || prompt.contains("~~~");
  }
}
