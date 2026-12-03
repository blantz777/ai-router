package com.lantz.airouter.classifier;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Edge cases of {@link FollowUp}: length and word-count limits, names at a pronoun, answers. */
@DisplayName("FollowUp edges")
class FollowUpMutationTest {

  private static final List<ChatMessage> IDIC =
      List.of(UserMessage.from("What does IDIC stand for?"));

  @Test
  @DisplayName("a follow-up may be exactly MAX_LENGTH characters, not one more")
  void maxLength() {
    final String exact = "it " + "a".repeat(FollowUp.MAX_LENGTH - 3);
    assertAll(
        () -> assertEquals(FollowUp.MAX_LENGTH, exact.length()),
        () -> assertTrue(FollowUp.isFollowUp(exact)),
        () -> assertFalse(FollowUp.isFollowUp(exact + "a")));
  }

  @Test
  @DisplayName("a prompt of exactly NEW_SUBJECT_MIN_WORDS words can name a new subject")
  void newSubjectAtMinWords() {
    assertAll(
        () -> assertTrue(FollowUp.namesNewSubject("Describe the changes in Java 28", IDIC)),
        () -> assertFalse(FollowUp.namesNewSubject("Describe changes in Java 28", IDIC)));
  }

  @Test
  @DisplayName("refersBack: continuing prompts, names before or after the first pronoun")
  void refersBack() {
    assertAll(
        () ->
            assertTrue(
                FollowUp.refersBack("And what about the Kessel Run record holder", IDIC),
                "continues by its first word, whatever it names"),
        () ->
            assertFalse(
                FollowUp.refersBack("Tell me about the Kessel Run and who holds its record", IDIC)),
        () ->
            assertTrue(
                FollowUp.refersBack("Tell me about the Kessel Run and who holds its record", null)),
        () ->
            assertFalse(
                FollowUp.refersBack("about the Kessel Run, its record", IDIC),
                "six words name a new subject before the pronoun"),
        () ->
            assertTrue(
                FollowUp.refersBack("who owned it before Han Solo did", IDIC),
                "the name comes after the pronoun"),
        () ->
            assertTrue(
                FollowUp.refersBack("explain more details about why His record stands", IDIC),
                "a name at the pronoun itself is the pronoun"));
  }

  @Test
  @DisplayName("the answer opening is the first answer with text after the question")
  void answerOpening() {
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
                        AiMessage.from("Answer.")))),
        () -> assertNull(FollowUp.withPreviousExchange(null, IDIC)));
  }

  @Test
  @DisplayName("questionText: null for other messages, empty when only injected chunks are left")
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
}
