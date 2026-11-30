package com.lantz.airouter.classifier;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import org.junit.jupiter.api.Test;

class RecentWindowTest {

  @Test
  void theNewsAndTheRecentPastNameAWindow() {
    assertThat(RecentWindow.of("What's new in this week's Java news?"))
        .contains(Duration.ofDays(7));
    assertThat(RecentWindow.of("latest Spring Boot news")).contains(Duration.ofDays(7));
    assertThat(RecentWindow.of("What are today’s top headlines?")).contains(Duration.ofDays(2));
    assertThat(RecentWindow.of("Who won the game last night?")).contains(Duration.ofDays(3));
    assertThat(RecentWindow.of("Any big releases this month?")).contains(Duration.ofDays(31));
  }

  @Test
  void theShorterExplicitTimeWinsOverNews() {
    assertThat(RecentWindow.of("Java news today")).contains(Duration.ofDays(2));
  }

  @Test
  void thePresentStateOfSomethingNamesNoWindow() {
    assertThat(RecentWindow.of("Who is the current CEO of Intel?")).isEmpty();
    assertThat(RecentWindow.of("Who is leading the polls right now?")).isEmpty();
    assertThat(RecentWindow.of("newsletter design tips")).isEmpty();
    assertThat(RecentWindow.of(null)).isEmpty();
  }
}
