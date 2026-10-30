package com.lantz.airouter.classifier;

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
 *       {@link com.lantz.airouter.rag.RagProbe})
 * </ul>
 *
 * <h2>Routing precedence</h2>
 *
 * The classifier is only consulted when the client sends {@code auto} as the model hint. Explicit
 * model names and short role aliases (e.g. {@code coder}, {@code planner}) bypass it entirely via
 * {@link com.lantz.airouter.service.ClusterService#SHORT_ALIASES}.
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
    "data model",
    "class diagram",
    "sequence diagram"
  };

  // ── Review signals ────────────────────────────────────────────────────────

  private static final String[] REVIEW_STRONG = {
    "review this code", "review the code", "critique this", "what's wrong with",
    "whats wrong with", "find bugs", "find issues", "check this code",
    "code review", "security review", "is this code correct", "analyse this code",
    "analyze this code"
  };

  // ── RAG signals ───────────────────────────────────────────────────────────

  private static final String[] RAG_SIGNALS = {
    "according to", "what does the document", "what does the doc",
    "search the documents", "find in the documents", "look up in",
    "based on the document", "from the knowledge base", "in the knowledge base"
  };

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
    "paint "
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
    if (prompt == null || prompt.isBlank()) {
      log.info("PromptClassifier: blank prompt → fast");
      return "fast";
    }

    final String lower = prompt.toLowerCase();
    final int len = prompt.length();

    // ── Very short prompts: conversational, or a quick factual question ───
    if (len < 30) {
      if (isQuestion(lower) && !containsAny(lower, IMAGE_SIGNALS)) {
        log.info("PromptClassifier: short question ({} chars) → probe", len);
        return "probe";
      }
      log.info("PromptClassifier: short prompt ({} chars) → fast", len);
      return "fast";
    }

    // ── Code ──────────────────────────────────────────────────────────────
    if (containsAny(lower, CODE_STRONG) || hasCodeBlock(prompt)) {
      log.info("PromptClassifier: code signal → code");
      return "code";
    }

    // ── Plan ──────────────────────────────────────────────────────────────
    if (containsAny(lower, PLAN_STRONG)) {
      log.info("PromptClassifier: plan signal → plan");
      return "plan";
    }

    // ── Review ────────────────────────────────────────────────────────────
    if (containsAny(lower, REVIEW_STRONG)) {
      log.info("PromptClassifier: review signal → review");
      return "review";
    }

    // ── RAG ───────────────────────────────────────────────────────────────
    if (containsAny(lower, RAG_SIGNALS)) {
      log.info("PromptClassifier: rag signal → rag");
      return "rag";
    }

    // ── Strong (complex general) ──────────────────────────────────────────
    if (containsAny(lower, STRONG_SIGNALS) || len > 300) {
      log.info("PromptClassifier: brainiac signal (len={}) → brainiac", len);
      return "brainiac";
    }

    // ── Fast image ────────────────────────────────────────────────────────
    if (containsAny(lower, IMAGE_SIGNALS)) {
      log.info("PromptClassifier: image signal → fast");
      return "fast";
    }

    // ── Simple factual question ───────────────────────────────────────────
    if (containsAny(lower, QUESTION_SIGNALS)) {
      log.info("PromptClassifier: question signal → probe");
      return "probe";
    }

    // ── Default: strong (conservative — unknown prompts get the better model) ──
    log.info("PromptClassifier: no signal matched (len={}) → brainiac (default)", len);
    return "brainiac";
  }

  // ── Private helpers ───────────────────────────────────────────────────────

  private static boolean containsAny(final String lower, final String... signals) {
    for (final String signal : signals) {
      if (lower.contains(signal)) return true;
    }
    return false;
  }

  /** Returns true if the lower-cased prompt ends with "?" or starts with a question word. */
  private static boolean isQuestion(final String lower) {
    final String trimmed = lower.strip();
    if (trimmed.endsWith("?")) return true;
    for (final String start : QUESTION_STARTS) {
      if (trimmed.startsWith(start)) return true;
    }
    return false;
  }

  /** Returns true if the prompt contains a fenced code block (``` or ~~~). */
  private static boolean hasCodeBlock(final String prompt) {
    return prompt.contains("```") || prompt.contains("~~~");
  }
}
