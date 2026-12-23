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

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import org.junit.jupiter.api.Test;

class RecentWindowTest {

  @Test
  void theNewsAndTheRecentPastNameAWindow() {
    assertThat(RecentWindow.of("What's new in this week's Java news?"))
        .contains(Duration.ofDays(8));
    assertThat(RecentWindow.of("latest Spring Boot news")).contains(Duration.ofDays(8));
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
