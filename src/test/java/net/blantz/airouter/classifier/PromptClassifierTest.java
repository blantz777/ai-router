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

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Exhaustive heuristic coverage for {@link PromptClassifier}. Each nested class targets one arm of
 * {@code classify()} so every keyword group, the code-block detector, the length thresholds, and
 * the {@code strong} default are exercised.
 *
 * <p>All category prompts are deliberately padded past the 30-character short-prompt cutoff so they
 * reach the keyword rules rather than returning {@code fast} early.
 */
@DisplayName("PromptClassifier")
class PromptClassifierTest {

  private final PromptClassifier classifier = new PromptClassifier();

  /**
   * The classifier keeps each signal's pattern once built, for the life of the JVM. Each test
   * starts without them, so it builds the patterns it relies on rather than reusing another's.
   */
  @BeforeEach
  void forgetBuiltPatterns() throws Exception {
    final Field words = PromptClassifier.class.getDeclaredField("WORDS");
    words.setAccessible(true);
    ((Map<?, ?>) words.get(null)).clear();
  }

  // ── Blank / null / short → fast ───────────────────────────────────────────

  @Nested
  @DisplayName("trivial inputs → fast")
  class Trivial {

    @Test
    @DisplayName("null prompt → fast")
    void nullPrompt() {
      assertEquals("fast", classifier.classify(null));
      assertEquals("blank prompt", classifier.decide(null).reason());
    }

    @Test
    @DisplayName("empty string → fast")
    void emptyPrompt() {
      assertEquals("fast", classifier.classify(""));
    }

    @Test
    @DisplayName("blank whitespace → fast")
    void blankPrompt() {
      assertEquals("fast", classifier.classify("    \t\n  "));
      assertEquals("blank prompt", classifier.decide("   ").reason());
    }

    @ParameterizedTest(name = "short prompt → fast: \"{0}\"")
    @ValueSource(
        strings = {"hi", "hello there", "a code review please", "thanks!", "can you draw a cat?"})
    @DisplayName("short non-questions (and short image asks) → fast")
    void shortPrompt(String prompt) {
      // All under 30 chars: short-circuit before any keyword check.
      assertEquals("fast", classifier.classify(prompt));
    }

    @ParameterizedTest(name = "short question → probe: \"{0}\"")
    @ValueSource(
        strings = {
          "What does IDIC stand for?",
          "what time is it now?",
          "Is it raining in Paris today?",
          "Who was Surak",
          "  how far is Vulcan  ",
          "define entropy",
          "explain warp drive"
        })
    @DisplayName("short questions (\"?\" or a question word) → probe")
    void shortQuestion(String prompt) {
      assertEquals("probe", classifier.classify(prompt));
    }

    @Test
    @DisplayName("a 30-character prompt is not short: its signals count")
    void thirtyCharactersIsNotShort() {
      final String prompt = "please write a function for me";
      assertEquals(30, prompt.length());
      assertEquals("code", classifier.decide(prompt).category());
    }
  }

  // ── Code ──────────────────────────────────────────────────────────────────

  @Nested
  @DisplayName("code signals → code")
  class Code {

    @ParameterizedTest(name = "code keyword → code: \"{0}\"")
    @ValueSource(
        strings = {
          "Please write a function that reverses a string",
          "I need you to write a method to sort the list",
          "write a class to model a bank account please",
          "implement a binary search over this array now",
          "implement this interface for the repository layer",
          "can you fix this bug in the pagination logic",
          "please fix the bug in the date parsing routine",
          "debug this null pointer exception for me please",
          "refactor this method to remove the duplication",
          "refactor the service layer to use constructor injection",
          "add error handling around the file read operations",
          "write a unit test for the discount calculator",
          "please write tests covering the edge cases here",
          "write a test that asserts the boundary condition",
          "generate code for a REST controller in Spring",
          "code this algorithm in Java for me right away",
          "convert this to TypeScript from the Python source",
          "translate this to Rust keeping the same behaviour",
          "write a script to back up the database nightly",
          "write a program that counts word frequencies now",
          "write a query to join orders and customers tables",
          "build the sql query for the monthly sales report",
          "give me a regex for matching email addresses here",
          "what regular expression matches a phone number?"
        })
    @DisplayName("CODE_STRONG keywords route to code")
    void codeKeywords(String prompt) {
      assertEquals("code", classifier.classify(prompt));
    }

    @Test
    @DisplayName("fenced code block with backticks → code")
    void backtickCodeBlock() {
      assertEquals(
          "code", classifier.classify("Take a look at this snippet:\n```\nint x = 1;\n```"));
    }

    @Test
    @DisplayName("fenced code block with tildes → code")
    void tildeCodeBlock() {
      assertEquals(
          "code", classifier.classify("Consider the following block:\n~~~\nint y = 2;\n~~~"));
    }
  }

  // ── Plan ──────────────────────────────────────────────────────────────────

  @Nested
  @DisplayName("plan signals → plan")
  class Plan {

    @ParameterizedTest(name = "plan keyword → plan: \"{0}\"")
    @ValueSource(
        strings = {
          "design a notification system for our mobile app",
          "design the schema for a multi-tenant platform",
          "architect a resilient event-driven pipeline here",
          "give me an implementation plan for the migration",
          "how should i implement rate limiting on the API?",
          "how should we implement caching across services?",
          "break this down into smaller actionable tasks now",
          "break down the onboarding flow into milestones",
          "give me a step by step plan for the rollout today",
          "what are the steps to implement single sign-on?",
          "what are the steps to build a recommendation engine",
          "walk through the system design for a chat backend",
          "propose an api design for the billing endpoints",
          "draft a database schema for an inventory system",
          "define the data model for the analytics warehouse",
          "produce a class diagram for the domain entities",
          "sketch a sequence diagram for the checkout flow"
        })
    @DisplayName("PLAN_STRONG keywords route to plan")
    void planKeywords(String prompt) {
      assertEquals("plan", classifier.classify(prompt));
    }
  }

  // ── Review ────────────────────────────────────────────────────────────────

  @Nested
  @DisplayName("review signals → review")
  class Review {

    @ParameterizedTest(name = "review keyword → review: \"{0}\"")
    @ValueSource(
        strings = {
          "please review this code and tell me the issues",
          "review the code in the service layer carefully",
          "critique this approach to error propagation here",
          "what's wrong with the locking in this routine?",
          "whats wrong with the way this loop terminates?",
          "find bugs hiding in the concurrency handling now",
          "find issues with the validation logic over here",
          "check this code for off-by-one mistakes carefully",
          "do a code review of the new authentication module",
          "perform a security review of the upload handler",
          "is this code correct for the leap-year calculation",
          "analyse this code path for hidden race conditions",
          "analyze this code to spot the memory leak source"
        })
    @DisplayName("REVIEW_STRONG keywords route to review")
    void reviewKeywords(String prompt) {
      assertEquals("review", classifier.classify(prompt));
    }
  }

  // ── RAG ───────────────────────────────────────────────────────────────────

  @Nested
  @DisplayName("rag signals → rag")
  class Rag {

    @ParameterizedTest(name = "rag keyword → rag: \"{0}\"")
    @ValueSource(
        strings = {
          "according to the policy, when does coverage start",
          "what does the document say about refund timelines",
          "what does the doc state regarding warranty claims",
          "please search the documents for the SLA clauses",
          "find in the documents the section on data retention",
          "look up in the manual the reset procedure please",
          "based on the document, who approves the budget here",
          "from the knowledge base, what is the escalation path",
          "in the knowledge base, where is the runbook stored"
        })
    @DisplayName("RAG_SIGNALS keywords route to rag")
    void ragKeywords(String prompt) {
      assertEquals("rag", classifier.classify(prompt));
    }

    @ParameterizedTest(name = "source says → rag: \"{0}\"")
    @ValueSource(
        strings = {
          "What does Baeldung Say about JPA?",
          "what do the Vulcan texts say about logic?",
          "How does Memory Alpha describe the Borg Queen?",
          "what did Surak write about emotions and control",
          "What does Baeldung recommend for connection pooling?",
          "How does the Spring guide explain transactions?"
        })
    @DisplayName("asking what a source says routes to rag")
    void sourceSays(String prompt) {
      assertEquals("rag", classifier.classify(prompt));
    }

    @Test
    @DisplayName("sourceTopic returns what a source question asks about")
    void sourceTopicExtracted() {
      assertAll(
          () ->
              assertEquals(
                  "JPA", PromptClassifier.sourceTopic("What does Baeldung Say about JPA?")),
          () ->
              assertEquals(
                  "the Borg Queen",
                  PromptClassifier.sourceTopic("How does Memory Alpha describe the Borg Queen?")),
          () ->
              assertEquals(
                  "emotions and control",
                  PromptClassifier.sourceTopic("what did Surak write about emotions and control")),
          () -> assertNull(PromptClassifier.sourceTopic("What does Baeldung say?")),
          () -> assertNull(PromptClassifier.sourceTopic("What does IDIC stand for?")),
          () -> assertNull(PromptClassifier.sourceTopic(null)));
    }

    @ParameterizedTest(name = "not a source question: \"{0}\"")
    @ValueSource(
        strings = {
          "What does IDIC stand for in Vulcan philosophy?",
          "how does a hash map handle collisions internally",
          "What do you think about the new Star Trek series?"
        })
    @DisplayName("ordinary what/how questions don't match the source pattern")
    void notSourceSays(String prompt) {
      assertEquals("probe", classifier.classify(prompt));
    }
  }

  // ── Strong ────────────────────────────────────────────────────────────────

  @Nested
  @DisplayName("strong signals → strong")
  class Strong {

    @ParameterizedTest(name = "strong keyword → strong: \"{0}\"")
    @ValueSource(
        strings = {
          "explain the difference between TCP and UDP here",
          "compare and contrast REST with gRPC for our needs",
          "what is the trade-off of sharding the database now",
          "describe the tradeoff between latency and accuracy",
          "give me the pros and cons of a monorepo strategy",
          "list the advantages and disadvantages of GraphQL",
          "please analyse the failure modes of this pipeline",
          "analyze the scalability of this queueing design now",
          "what are the implications of eventual consistency",
          "do a deep dive into the garbage collector behaviour",
          "explain transactions in detail with isolation levels",
          "thoroughly cover the CAP theorem with examples too",
          "give a comprehensive overview of OAuth2 flows here",
          "elaborate on the actor model and its guarantees too",
          "walk me through the consensus algorithm in Raft now",
          "explain in depth how TLS handshakes are negotiated",
          "what is the best approach to zero-downtime deploys",
          "which approach scales better for write-heavy loads",
          "which is better for our case, Postgres or Mongo here",
          "evaluate the resilience of this retry strategy now",
          "give an assessment of the current caching strategy",
          "what is your recommendation for the message broker",
          "should i use a queue or a stream for this workload",
          "should we use microservices or a modular monolith"
        })
    @DisplayName("STRONG_SIGNALS keywords route to strong")
    void strongKeywords(String prompt) {
      assertEquals("brainiac", classifier.classify(prompt));
    }

    @Test
    @DisplayName(
        "very long prompt (>300 chars) with no keyword → strong; exactly 300 is only the default")
    void longPromptIsStrong() {
      // No code/plan/review/rag/strong keyword, but length alone pushes it to strong.
      String filler = "lorem ipsum dolor sit amet ".repeat(15); // > 300 chars
      assertEquals("brainiac", classifier.classify(filler));

      // Both end on brainiac, but only past 300 is it a decision: at 300 nothing matched, so a
      // follow-up may still be joined to its previous question.
      final String text = "zebra ".repeat(60);
      final PromptClassifier.Decision at300 = classifier.decide(text.substring(0, 300));
      final PromptClassifier.Decision at301 = classifier.decide(text.substring(0, 300) + "z");
      assertAll(
          () -> assertEquals("brainiac", at300.category()),
          () -> assertTrue(at300.fallback()),
          () -> assertEquals("brainiac", at301.category()),
          () -> assertFalse(at301.fallback()),
          () -> assertTrue(at301.reason().startsWith("brainiac signal")));
    }
  }

  // ── Fast signals ──────────────────────────────────────────────────────────

  @Nested
  @DisplayName("image signals → fast")
  class Fast {

    @ParameterizedTest(name = "fast keyword → fast: \"{0}\"")
    @ValueSource(
        strings = {
          "generate an image of a serene mountain lake scene",
          "generate a picture of a cat wearing a tiny hat now",
          "draw a quick sketch of a sailboat at sunset please",
          "create an image of a futuristic city at nighttime",
          "create a picture of a cozy reading nook with books",
          "make an image of a robot tending a garden outdoors",
          "make a picture of a snowy cabin in the deep woods",
          "paint a watercolor of a quiet harbour in the morning"
        })
    @DisplayName("IMAGE_SIGNALS keywords route to fast (>=30 chars, no stronger signal)")
    void imageKeywords(String prompt) {
      assertEquals("fast", classifier.classify(prompt));
    }
  }

  // ── Question signals → probe ──────────────────────────────────────────────

  @Nested
  @DisplayName("question signals → probe")
  class Probe {

    @ParameterizedTest(name = "question keyword → probe: \"{0}\"")
    @ValueSource(
        strings = {
          "what is the boiling point of water at sea level now",
          "what are the primary colors used in this painting?",
          "who is the current secretary general of the body?",
          "who was the first person to walk on the moon ever?",
          "when did the second world war finally come to an end",
          "when was the printing press first invented in Europe",
          "where is the tallest waterfall located in the world",
          "where was the treaty originally signed back in history",
          "how do i reset my router to factory default settings",
          "how do you make a classic french omelette properly?",
          "what does this acronym stand for in networking terms",
          "tell me please what is a hyperspace route"
        })
    @DisplayName(
        "QUESTION_SIGNALS keywords, anywhere in the prompt, route to probe (>=30 chars, no"
            + " stronger signal)")
    void questionKeywords(String prompt) {
      assertEquals("probe", classifier.classify(prompt));
    }

    @ParameterizedTest(name = "question-word start → probe: \"{0}\"")
    @ValueSource(
        strings = {
          "Who designed the Enterprise-D's warp core?",
          "what year did the Federation sign the Khitomer Accords",
          "  When did Surak lead the Time of Awakening on Vulcan?",
          "where did the Battle of Wolf 359 take place exactly?",
          "which starship did Captain Pike command before Kirk?",
          "how many parsecs long was the Kessel Run supposedly?",
          "who's the founder of the Vulcan philosophy of logic?",
          "what's the registry number of the USS Defiant again?",
          "define the Prime Directive as Starfleet officers use it"
        })
    @DisplayName("a longer prompt starting with a factual question word routes to probe")
    void factualQuestionStarts(String prompt) {
      assertEquals("probe", classifier.classify(prompt));
    }

    @ParameterizedTest(name = "reasoning question → brainiac: \"{0}\"")
    @ValueSource(
        strings = {
          "why did the Romulans and Vulcans split into two peoples?",
          "explain why warp travel damages subspace over time please"
        })
    @DisplayName("long \"why\"/\"explain\" questions stay on brainiac")
    void reasoningQuestionsStayBrainiac(String prompt) {
      assertEquals("brainiac", classifier.classify(prompt));
    }
  }

  // ── Default ───────────────────────────────────────────────────────────────

  @Nested
  @DisplayName("no signal matched → strong (default)")
  class Default {

    @ParameterizedTest(name = "no-signal default → strong: \"{0}\"")
    @ValueSource(
        strings = {
          "The quarterly results were mixed across regions.",
          "Our team shipped the new dashboard last sprint ok.",
          "The garden looks lovely this time of the year too."
        })
    @DisplayName("medium-length prompt with no keyword → strong")
    void noSignalDefault(String prompt) {
      // >= 30 chars, matches no code/plan/review/rag/strong/fast keyword, <= 300 chars.
      assertEquals("brainiac", classifier.classify(prompt));
    }
  }

  // ── Precedence ────────────────────────────────────────────────────────────

  @Nested
  @DisplayName("ordering precedence")
  class Precedence {

    @Test
    @DisplayName("code wins over review when both keywords present")
    void codeBeatsReview() {
      // Contains both "fix this bug" (code) and "review this code" (review); code is checked first.
      assertEquals("code", classifier.classify("review this code and also fix this bug for me"));
    }

    @Test
    @DisplayName("plan wins over strong when both keywords present")
    void planBeatsStrong() {
      // Contains "design a" (plan) and "compare and contrast" (strong); plan is checked first.
      assertEquals(
          "plan", classifier.classify("design a service and compare and contrast the options"));
    }
  }

  @Nested
  @DisplayName("isFallback")
  class Fallback {

    @Test
    @DisplayName("true only when no rule matched and brainiac is the default")
    void fallbackOnlyForNoSignal() {
      assertAll(
          () ->
              assertTrue(
                  classifier.isFallback("Provide me a more detailed contents of the course")),
          () -> assertFalse(classifier.isFallback("compare and contrast these two approaches now")),
          () -> assertFalse(classifier.isFallback("What does IDIC stand for?")),
          () ->
              assertFalse(classifier.isFallback("who designed the warp core of the Enterprise-D")),
          () -> assertFalse(classifier.isFallback(null)));
    }
  }

  @org.junit.jupiter.api.Nested
  @org.junit.jupiter.api.DisplayName("everyday questions that only look like a signal")
  class NotSignals {
    @org.junit.jupiter.params.ParameterizedTest(name = "\"{0}\" is not {1}")
    @org.junit.jupiter.params.provider.CsvSource(
        delimiter = '|',
        value = {
          "What's wrong with my sourdough starter? It is flat and smells sour|review",
          "What was the architecture of the Enterprise-D compared to the original?|plan",
          "What is the data model behind Spring Data JPA repositories?|plan",
          "I want to paint my fence this weekend, which stain lasts longest?|fast",
        })
    void notThatRoute(final String prompt, final String route) {
      org.junit.jupiter.api.Assertions.assertNotEquals(route, classifier.decide(prompt).category());
    }

    @Test
    @DisplayName("code words alone, without \"what's wrong with\", are no review")
    void codeWordsAloneAreNoReview() {
      final PromptClassifier.Decision d =
          classifier.decide("tell me about the history of the json format please");
      assertAll(() -> assertEquals("brainiac", d.category()), () -> assertTrue(d.fallback()));
    }

    @Test
    @DisplayName("signals match whole words: not inside a longer word, at either end")
    void signalsMatchWholeWords() {
      assertAll(
          () ->
              assertTrue(
                  classifier.decide("please redraw the whole scene for the kids").fallback(),
                  "\"draw \" isn't in \"redraw\""),
          () ->
              assertTrue(
                  classifier.decide("tell me about the architecture of the Enterprise").fallback(),
                  "\"architect\" isn't in \"architecture\""),
          () ->
              assertEquals(
                  "image signal",
                  classifier.decide("please draw a cat for the kids right now").reason(),
                  "a signal ending in a space needs no word end after it"));
    }
  }
}
