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

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * How far back a news question reaches (Ai-router#31): "today's headlines" means the last day or
 * so, "this week's Java news" the last week. The router uses it to look for recent feed items and
 * dated pages in the knowledge base ({@code published_at}) before a web search.
 *
 * <p>Only words about the news and the recent past count. "Current", "currently" and "right now"
 * ask about the present state of something (a price, a score, who holds an office), which the
 * knowledge base's dated items don't answer, so they name no window and keep their web search.
 */
public final class RecentWindow {

  /** A window and the words that name it; the first that matches wins. */
  private record Rule(Pattern words, Duration window) {}

  /** Two days: "today" in another time zone is still yesterday here. */
  private static final Duration DAY = Duration.ofDays(2);

  /**
   * Eight days: a weekly roundup published a day before the question is still this week's news
   * (2026-11-30: InfoQ's Nov 16 roundup, out on Nov 23 at 15:30, missed a 7-day window by three
   * hours).
   */
  private static final Duration WEEK = Duration.ofDays(8);

  private static final List<Rule> RULES =
      List.of(
          new Rule(
              words(
                  "today|today's|tonight|tonight's|this morning|this afternoon|this evening"
                      + "|breaking"),
              DAY),
          new Rule(words("yesterday|yesterday's|last night"), Duration.ofDays(3)),
          new Rule(words("this month|this month's"), Duration.ofDays(31)),
          new Rule(
              words(
                  "this week|this week's|this weekend|latest|newest|recent|recently|news"
                      + "|headlines|what's happening|what is happening"),
              WEEK));

  private RecentWindow() {}

  private static Pattern words(final String alternatives) {
    return Pattern.compile("(?<![\\w'])(?:" + alternatives + ")(?![\\w'])");
  }

  /**
   * Returns how far back the prompt's news question reaches.
   *
   * @param prompt the user prompt
   * @return the window, or empty when the prompt names no recent time or news
   */
  public static Optional<Duration> of(final String prompt) {
    if (prompt == null) return Optional.empty();
    final String lower = prompt.toLowerCase(Locale.ROOT).replace('’', '\'');
    return RULES.stream()
        .filter(rule -> rule.words().matcher(lower).find())
        .map(Rule::window)
        .findFirst();
  }
}
