package com.lantz.airouter.classifier;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class SpokenAskTest {

  @Test
  void removesTheRequestToSpeak() {
    assertThat(SpokenAsk.strip("What is Java JPA? Speak the response"))
        .isEqualTo("What is Java JPA");
    assertThat(
            SpokenAsk.strip(
                "Describe for me the changes in Java version 28. And speak the response"))
        .isEqualTo("Describe for me the changes in Java version 28");
    assertThat(SpokenAsk.strip("Read it to me: how does a fridge work?"))
        .isEqualTo("how does a fridge work?");
    assertThat(SpokenAsk.strip("Explain JPA and say it out loud please.")).isEqualTo("Explain JPA");
    assertThat(SpokenAsk.strip("What are the major changes in Java 27? Read the answer to me"))
        .isEqualTo("What are the major changes in Java 27");
    assertThat(SpokenAsk.strip("Answer aloud, what is IDIC?")).isEqualTo("what is IDIC?");
  }

  @Test
  void keepsPromptsThatOnlyMentionSpeaking() {
    assertThat(SpokenAsk.strip("How do I read a file in Java?"))
        .isEqualTo("How do I read a file in Java?");
    assertThat(SpokenAsk.strip("Read me the news headlines"))
        .isEqualTo("Read me the news headlines");
    assertThat(SpokenAsk.strip("Add a read-aloud button")).isEqualTo("Add a read-aloud button");
    assertThat(SpokenAsk.strip("How do screen readers read text aloud?"))
        .isEqualTo("How do screen readers read text aloud?");
    assertThat(SpokenAsk.strip("Write a program that will speak the result of a dice roll"))
        .isEqualTo("Write a program that will speak the result of a dice roll");
    assertThat(SpokenAsk.strip("Speak the response")).isEqualTo("Speak the response");
    assertThat(SpokenAsk.strip(null)).isNull();
    assertThat(SpokenAsk.strip("  ")).isEqualTo("  ");
  }
}
