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

import static org.junit.jupiter.api.Assertions.*;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.UserMessage;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class FollowUpTest {

  @ParameterizedTest(name = "follow-up: \"{0}\"")
  @ValueSource(
      strings = {
        "What does its symbol look like?",
        "Who is famous for completing it?",
        "Summariize his main JPA course",
        "Summarize that course",
        "Where do they live?"
      })
  @DisplayName("short prompts that refer back are follow-ups")
  void followUps(String prompt) {
    assertTrue(FollowUp.isFollowUp(prompt));
  }

  @ParameterizedTest(name = "not a follow-up: \"{0}\"")
  @NullAndEmptySource
  @ValueSource(strings = {"   ", "What does IDIC stand for?", "Who was Surak?", "Hithere"})
  @DisplayName("blank prompts and prompts that name their subject are not follow-ups")
  void notFollowUps(String prompt) {
    assertFalse(FollowUp.isFollowUp(prompt));
  }

  @Test
  @DisplayName("a long prompt is not a follow-up even with a pronoun: MAX_LENGTH is the most")
  void longPromptNotFollowUp() {
    String prompt = "Explain it " + "in great detail ".repeat(10);
    assertTrue(prompt.length() > FollowUp.MAX_LENGTH);
    assertFalse(FollowUp.isFollowUp(prompt));
    String exact = "it " + "a".repeat(FollowUp.MAX_LENGTH - 3);
    assertAll(
        () -> assertEquals(FollowUp.MAX_LENGTH, exact.length()),
        () -> assertTrue(FollowUp.isFollowUp(exact)),
        () -> assertFalse(FollowUp.isFollowUp(exact + "a")));
  }

  @Test
  @DisplayName("a follow-up is joined to the most recent earlier user question")
  void joinsPreviousQuestion() {
    List<ChatMessage> history =
        List.of(
            UserMessage.from("What is the Kessel Run?"),
            AiMessage.from("A hyperspace route."),
            UserMessage.from("What does IDIC stand for?"),
            AiMessage.from("Infinite Diversity in Infinite Combinations."));
    assertEquals(
        "What does IDIC stand for?\nWhat does its symbol look like?",
        FollowUp.contextual("What does its symbol look like?", history));
  }

  @Test
  @DisplayName("the current prompt already in history is skipped")
  void skipsCurrentPrompt() {
    List<ChatMessage> history =
        List.of(
            UserMessage.from("What does IDIC stand for?"),
            AiMessage.from("Infinite Diversity."),
            UserMessage.from("What does its symbol look like?"));
    assertEquals(
        "What does IDIC stand for?\nWhat does its symbol look like?",
        FollowUp.contextual("What does its symbol look like?", history));
  }

  @Test
  @DisplayName("retrieved chunks LangChain4j stored with a RAG question are dropped")
  void stripsInjectedContent() {
    List<ChatMessage> history =
        List.of(
            UserMessage.from(
                "What does IDIC stand for?\n\nAnswer using the following information:\nchunk"),
            AiMessage.from("Infinite Diversity."));
    assertEquals(
        "What does IDIC stand for?\nWhat does its symbol look like?",
        FollowUp.contextual("What does its symbol look like?", history));
  }

  @Test
  @DisplayName("image-only and blank user messages are skipped")
  void skipsNonTextMessages() {
    List<ChatMessage> history =
        List.of(
            UserMessage.from("Who was Surak?"),
            UserMessage.from(TextContent.from("look"), ImageContent.from("http://x/i.png")),
            UserMessage.from("   "));
    assertEquals(
        "Who was Surak?\nWhere was he born?", FollowUp.contextual("Where was he born?", history));
  }

  @Test
  @DisplayName("no earlier question, no history or not a follow-up → prompt unchanged")
  void unchanged() {
    assertAll(
        () -> assertEquals("Where was he born?", FollowUp.contextual("Where was he born?", null)),
        () ->
            assertEquals(
                "Where was he born?",
                FollowUp.contextual("Where was he born?", List.of(AiMessage.from("hi")))),
        () ->
            assertEquals(
                "Who was Surak?",
                FollowUp.contextual("Who was Surak?", List.of(UserMessage.from("What is IDIC?")))));
  }

  @Test
  @DisplayName("withPrevious joins the previous question whatever the prompt's wording")
  void withPreviousJoinsAnyPrompt() {
    List<ChatMessage> history =
        List.of(
            UserMessage.from("Summariize his main JPA course"),
            AiMessage.from("Learn Spring Data JPA"));
    assertAll(
        () ->
            assertEquals(
                "Summariize his main JPA course\nProvide more detail",
                FollowUp.withPrevious("Provide more detail", history)),
        () ->
            assertEquals("Provide more detail", FollowUp.withPrevious("Provide more detail", null)),
        () -> assertNull(FollowUp.withPrevious(null, history)),
        () ->
            assertEquals(
                "Provide more detail", FollowUp.withPrevious("Provide more detail", List.of())));
  }

  @Test
  @DisplayName(
      "withPreviousExchange adds the first sentence of the previous answer, markdown removed")
  void exchangeAddsAnswerOpening() {
    List<ChatMessage> history =
        List.of(
            UserMessage.from("Summariize his main JPA course"),
            AiMessage.from(
                "**Baeldung** offers a course titled \"Learn Spring Data JPA\". It covers repositories."));
    assertEquals(
        "Summariize his main JPA course\nBaeldung offers a course titled \"Learn Spring Data JPA\".\n"
            + "Provide more detail",
        FollowUp.withPreviousExchange("Provide more detail", history));
  }

  @Test
  @DisplayName("withPreviousExchange caps a long opening and skips a short first sentence")
  void exchangeCapsOpening() {
    String longAnswer = "Yes. " + "word ".repeat(80);
    List<ChatMessage> history = List.of(UserMessage.from("Q?"), AiMessage.from(longAnswer));
    String opening = FollowUp.withPreviousExchange("more", history).split("\n")[1];
    assertAll(
        () -> assertTrue(opening.startsWith("Yes. word")),
        () -> assertTrue(opening.length() <= FollowUp.ANSWER_OPENING_MAX));
  }

  @Test
  @DisplayName("withPreviousExchange without an answer, question or history")
  void exchangeMissingParts() {
    assertAll(
        () ->
            assertEquals(
                "Q?\nmore", FollowUp.withPreviousExchange("more", List.of(UserMessage.from("Q?")))),
        () ->
            assertEquals(
                "Q?\nmore",
                FollowUp.withPreviousExchange(
                    "more", List.of(UserMessage.from("Q?"), AiMessage.from("   ")))),
        () -> assertEquals("more", FollowUp.withPreviousExchange("more", List.of())),
        () -> assertEquals("more", FollowUp.withPreviousExchange("more", null)),
        () -> assertNull(FollowUp.withPreviousExchange(null, List.of())),
        () ->
            assertNull(
                FollowUp.withPreviousExchange(
                    null, List.of(UserMessage.from("What does IDIC stand for?")))));
  }

  @Test
  @DisplayName("withPreviousExchange takes the first answer with text after the question")
  void exchangeTakesTheFirstAnswerWithText() {
    final AiMessage toolOnly =
        AiMessage.from(
            List.of(ToolExecutionRequest.builder().id("1").name("web").arguments("{}").build()));
    assertAll(
        () ->
            assertEquals(
                "Q?\nFirst answer.\nmore",
                FollowUp.withPreviousExchange(
                    "more",
                    List.of(
                        UserMessage.from("Q?"),
                        AiMessage.from("First answer."),
                        AiMessage.from("Second answer.")))),
        // A model turn that only called a tool said nothing about the subject.
        () ->
            assertEquals(
                "Q?\nAnswer.\nmore",
                FollowUp.withPreviousExchange(
                    "more", List.of(UserMessage.from("Q?"), toolOnly, AiMessage.from("Answer.")))),
        () ->
            assertEquals(
                "Q?\nAnswer.\nmore",
                FollowUp.withPreviousExchange(
                    "more",
                    List.of(
                        UserMessage.from("Q?"),
                        SystemMessage.from("sys"),
                        AiMessage.from("Answer.")))));
  }

  @Test
  @DisplayName(
      "a message's question: none for a model's turn, empty when only retrieved chunks are left")
  void questionText() {
    assertAll(
        () -> assertNull(FollowUp.questionText(AiMessage.from("x"))),
        () ->
            assertEquals(
                "",
                FollowUp.questionText(
                    UserMessage.from("\n\nAnswer using the following information: chunk"))),
        () ->
            assertEquals(
                "What is X?",
                FollowUp.questionText(
                    UserMessage.from(
                        "What is X?\n\nAnswer using the following information: chunk"))));
  }

  @Test
  @DisplayName("namesNewSubject: a name or number the previous question lacks, in a longer prompt")
  void namesNewSubject() {
    final List<ChatMessage> idic =
        List.of(
            UserMessage.from("What does IDIC stand for?"), AiMessage.from("Infinite Diversity."));
    final List<ChatMessage> jpa =
        List.of(UserMessage.from("Summarize his main JPA course"), AiMessage.from("Learn JPA."));
    assertAll(
        () ->
            assertTrue(
                FollowUp.namesNewSubject("Describe for me the changes in Java version 28", idic)),
        // Six words are enough to name a new subject; five are not.
        () -> assertTrue(FollowUp.namesNewSubject("Describe the changes in Java 28", idic)),
        () -> assertFalse(FollowUp.namesNewSubject("Describe changes in Java 28", idic)),
        // A bare number isn't a name ("explain step 2 of the philosophy in more detail").
        () ->
            assertFalse(
                FollowUp.namesNewSubject("what were the changes made in release 27 then", idic)),
        () ->
            assertFalse(
                FollowUp.namesNewSubject("Explain step 2 of the philosophy in more detail", idic)),
        // A capital after a comma starts a clause, not a name.
        () -> assertFalse(FollowUp.namesNewSubject("Ok, Now give me more details please", idic)),
        // Nothing new named: a continuation.
        () ->
            assertFalse(
                FollowUp.namesNewSubject("Provide me a more detailed contents of the course", jpa)),
        () ->
            assertFalse(
                FollowUp.namesNewSubject("Give me more detail about the JPA part please", jpa)),
        // A sentence's first word and "I" aren't names.
        () ->
            assertFalse(
                FollowUp.namesNewSubject("Tell me more. Explain what I should know here", idic)),
        // Short prompts follow on even when they name something new.
        () -> assertFalse(FollowUp.namesNewSubject("How about Vulcan?", idic)),
        () ->
            assertFalse(
                FollowUp.namesNewSubject("Describe the changes in Java version 28", List.of())),
        () -> assertFalse(FollowUp.namesNewSubject(null, idic)),
        () ->
            assertFalse(FollowUp.namesNewSubject("Describe the changes in Java version 28", null)));
  }

  @Test
  @DisplayName("refersBack: a new subject named before the pronoun stands alone; carrying on joins")
  void refersBack() {
    final List<ChatMessage> idic =
        List.of(
            UserMessage.from("What does IDIC stand for?"), AiMessage.from("Infinite Diversity."));
    final List<ChatMessage> falcon =
        List.of(
            UserMessage.from("Tell me about the Millennium Falcon"),
            AiMessage.from("A freighter."));
    assertAll(
        () ->
            assertFalse(
                FollowUp.refersBack("Tell me about the Kessel Run and who holds its record", idic)),
        () ->
            assertFalse(
                FollowUp.refersBack(
                    "Describe the changes in Java 28 and how it affects records", idic)),
        () ->
            assertTrue(
                FollowUp.refersBack("Tell me about the Kessel Run and who holds its record", null),
                "with no earlier question there is nothing to compare its names with"),
        () ->
            assertFalse(
                FollowUp.refersBack("about the Kessel Run, its record", idic),
                "six words name a new subject before the pronoun"),
        () ->
            assertTrue(
                FollowUp.refersBack("And what about the Kessel Run record holder", idic),
                "continues by its first word, whatever it names"),
        () ->
            assertTrue(
                FollowUp.refersBack("who owned it before Han Solo did", idic),
                "the name comes after the pronoun"),
        () ->
            assertTrue(
                FollowUp.refersBack("explain more details about why His record stands", idic),
                "a name at the pronoun itself is the pronoun"),
        () -> assertTrue(FollowUp.refersBack("Who owned it before Han?", falcon)),
        () -> assertTrue(FollowUp.refersBack("Which JEPs target it?", idic)),
        () -> assertTrue(FollowUp.refersBack("what does its symbol look like?", idic)),
        () -> assertTrue(FollowUp.refersBack("And what about 27?", idic)),
        () -> assertTrue(FollowUp.refersBack("how about Python?", idic)),
        () -> assertTrue(FollowUp.refersBack("what is it?", null)),
        () -> assertFalse(FollowUp.refersBack("What is the Kessel Run?", idic)),
        () ->
            assertEquals(
                "What does IDIC stand for?\nAnd what about 27?",
                FollowUp.contextual("And what about 27?", idic)));
  }

  @Test
  @DisplayName("an earlier question's request to speak the answer is left out of the joined text")
  void earlierSpokenAskStripped() {
    final List<ChatMessage> jpa =
        List.of(
            UserMessage.from("What is Java JPA? And speak the response"),
            AiMessage.from("JPA is the Java Persistence API."));
    assertEquals(
        "What is Java JPA\nwhat are its main annotations?",
        FollowUp.withPrevious("what are its main annotations?", jpa));
  }
}
