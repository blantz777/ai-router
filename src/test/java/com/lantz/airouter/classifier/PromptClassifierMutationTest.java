package com.lantz.airouter.classifier;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Boundaries of {@link PromptClassifier#decide} and how its signals match as whole words. */
@DisplayName("PromptClassifier edges")
class PromptClassifierMutationTest {

  private final PromptClassifier classifier = new PromptClassifier();

  /** Empties the signal-pattern cache, so each test builds its patterns afresh. */
  @BeforeEach
  void clearPatternCache() throws Exception {
    final Field words = PromptClassifier.class.getDeclaredField("WORDS");
    words.setAccessible(true);
    ((Map<?, ?>) words.get(null)).clear();
  }

  @Test
  @DisplayName("a blank or null prompt is decided as blank")
  void blank() {
    assertAll(
        () -> assertEquals("blank prompt", classifier.decide("   ").reason()),
        () -> assertEquals("blank prompt", classifier.decide(null).reason()));
  }

  @Test
  @DisplayName("a 30-character prompt is not short: its signals count")
  void shortBoundary() {
    final String prompt = "please write a function for me";
    assertEquals(30, prompt.length());
    assertEquals("code", classifier.decide(prompt).category());
  }

  @Test
  @DisplayName("over 300 characters is brainiac by length; exactly 300 is the default")
  void longBoundary() {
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

  @Test
  @DisplayName("a short prompt ending in ? is a question without a question word")
  void shortQuestionMark() {
    assertEquals("probe", classifier.decide("Is it raining in Paris today?").category());
  }

  @Test
  @DisplayName("a question signal counts anywhere in the prompt, not only at its start")
  void questionSignalInside() {
    assertEquals(
        "probe", classifier.decide("tell me please what is a hyperspace route").category());
  }

  @Test
  @DisplayName("code words alone, without \"what's wrong with\", are no review")
  void codeWordsAloneNoReview() {
    final PromptClassifier.Decision d =
        classifier.decide("tell me about the history of the json format please");
    assertAll(() -> assertEquals("brainiac", d.category()), () -> assertTrue(d.fallback()));
  }

  @Test
  @DisplayName("signals match whole words: not inside a longer word, at either end")
  void wholeWords() {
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
