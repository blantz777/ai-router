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
package net.blantz.airouter.service;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.blantz.mcp.api.ToolDefinition;
import net.blantz.mcp.api.ToolParameter;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Where the user is, for a request that needs a place and names none (Ai-router#51): "should I wear
 * a coat today?", "weather around me", "restaurants near me". Without it such a request ran a tool
 * on a guess or fell to plain chat, which has no tools and didn't ask.
 *
 * <p>The place is, in order: the one the user gave earlier in the conversation (kept per session,
 * in memory only), else the configured one ({@code router.user-place}; blank: none). With neither,
 * {@link KeywordToolDispatcher} asks once, and the answer is kept for the session. Nothing is ever
 * guessed from the client's address.
 */
@Component
public class UserPlace {

  /** Sessions whose place, or whose open question, is kept; past it the oldest go first. */
  static final int MAX_SESSIONS = 2000;

  /** How long a "where are you?" waits for its answer. */
  static final Duration ASK_FOR = Duration.ofMinutes(10);

  /** The longest reply taken as a place, in characters and in words. */
  static final int MAX_PLACE = 80;

  static final int MAX_WORDS = 8;

  /**
   * A tool call waiting for the user's place.
   *
   * @param tool the tool to run
   * @param args its other arguments
   * @param parameter the argument the place goes in
   * @param question what the user asked, for the answer
   * @param at when the user was asked
   */
  public record Asked(
      String tool, ObjectNode args, String parameter, String question, Instant at) {}

  // The names a parameter that takes a place goes by.
  private static final Set<String> PLACE_PARAMETERS =
      Set.of("location", "city", "place", "address", "where");

  // What people write for "where I am". As a whole value these name no place; "home" came from
  // the fast model for "how's the weather at home?" (2026-12-24).
  private static final Set<String> THE_USER =
      Set.of(
          "me",
          "us",
          "home",
          "my home",
          "my house",
          "my place",
          "my town",
          "my neighborhood",
          "my neighbourhood",
          "nearby",
          "near me",
          "around me",
          "close to me",
          "around here",
          "near here",
          "where i am",
          "where i live",
          "where we are",
          "outside",
          "local",
          "locally");

  private static final Pattern LEADING_WORD =
      Pattern.compile("^(?:in|at|near|around|for)\\s+", Pattern.CASE_INSENSITIVE);

  private static final Pattern TRAILING_MARKS = Pattern.compile("[.!?,]+$");

  // "I'm in Boston", "we live near Lyon", "in Paris": what comes before the place in a reply.
  private static final Pattern REPLY_LEAD =
      Pattern.compile(
          "^(?:(?:i'm|i am|we're|we are|it's|it is|i live|we live)\\s+)?(?:(?:in|at|near)\\s+)?",
          Pattern.CASE_INSENSITIVE);

  private static final Pattern HAS_A_LETTER = Pattern.compile("\\p{L}");

  private static final Pattern NEAR_ME =
      Pattern.compile(
          "\\b(?:near|around|close to) (?:me|here)\\b|\\bnearby\\b"
              + "|\\bin my (?:area|city|town|neighbou?rhood)\\b",
          Pattern.CASE_INSENSITIVE);

  private final String configured;
  private final Clock clock;
  private final Map<String, String> places;
  private final Map<String, Asked> asked;

  /**
   * Creates the store.
   *
   * @param configured the place used when the conversation gave none ({@code router.user-place});
   *     blank: the user is asked
   */
  @Autowired
  public UserPlace(@Value("${router.user-place:}") final String configured) {
    this(configured, Clock.systemUTC(), MAX_SESSIONS);
  }

  UserPlace(final String configured, final Clock clock, final int maxSessions) {
    this.configured = configured.strip();
    this.clock = clock;
    this.places = bounded(maxSessions, true);
    this.asked = bounded(maxSessions, false);
  }

  private static <V> Map<String, V> bounded(final int max, final boolean byUse) {
    return Collections.synchronizedMap(
        new LinkedHashMap<>(16, 0.75f, byUse) {
          private static final long serialVersionUID = 1L;

          @Override
          protected boolean removeEldestEntry(final Map.Entry<String, V> eldest) {
            return size() > max;
          }
        });
  }

  /**
   * The user's place for a session.
   *
   * @param sid the session
   * @return the place given in the conversation, else the configured one; empty when neither
   */
  public Optional<String> of(final String sid) {
    final String given = places.get(sid);
    if (given != null) return Optional.of(given);
    return configured.isEmpty() ? Optional.empty() : Optional.of(configured);
  }

  /**
   * Keeps the place the user gave, for the rest of the session.
   *
   * @param sid the session
   * @param place the place
   */
  public void remember(final String sid, final String place) {
    places.put(sid, place);
  }

  /**
   * Holds a tool call until the user says where they are.
   *
   * @param sid the session
   * @param tool the tool
   * @param args its other arguments
   * @param parameter the argument the place goes in
   * @param question what the user asked
   */
  public void ask(
      final String sid,
      final String tool,
      final ObjectNode args,
      final String parameter,
      final String question) {
    asked.put(sid, new Asked(tool, args, parameter, question, clock.instant()));
  }

  /**
   * Whether a call is waiting for this session's place.
   *
   * @param sid the session
   * @return whether the user was asked within {@link #ASK_FOR}
   */
  public boolean asked(final String sid) {
    return current(asked.get(sid)).isPresent();
  }

  /**
   * Takes the call waiting for this session's place; it waits no longer either way.
   *
   * @param sid the session
   * @return the call, or empty when there is none or its time is up
   */
  public Optional<Asked> take(final String sid) {
    return current(asked.remove(sid));
  }

  private Optional<Asked> current(final @Nullable Asked call) {
    if (call == null || call.at().plus(ASK_FOR).isBefore(clock.instant())) return Optional.empty();
    return Optional.of(call);
  }

  /**
   * The parameter of a tool that takes a place.
   *
   * @param tool the tool
   * @return the first parameter named location, city, place, address or where; empty when none
   */
  public static Optional<String> parameter(final ToolDefinition tool) {
    return tool.parameters().stream()
        .map(ToolParameter::name)
        .filter(n -> PLACE_PARAMETERS.contains(n.toLowerCase(Locale.ROOT)))
        .findFirst();
  }

  /**
   * Whether a value read for a place names no place but points at the user ("near me", "here", "my
   * area", "home") or at nothing ("today", ""), so the user's own place is what is meant.
   *
   * @param value the value
   * @return whether the user's place should stand in for it
   */
  public static boolean meansTheUser(final String value) {
    final String whole =
        TRAILING_MARKS
            .matcher(value.strip().toLowerCase(Locale.ROOT).replace('\u2019', '\''))
            .replaceFirst("")
            .strip();
    final String bare = LEADING_WORD.matcher(whole).replaceFirst("");
    return bare.isEmpty()
        || THE_USER.contains(whole)
        || THE_USER.contains(bare)
        || ToolArgumentReader.NAMES_NOTHING.contains(bare);
  }

  /**
   * The place in a reply to "where are you?": "Boston", "I'm in St. Louis, Missouri.", "near Lyon".
   *
   * @param reply what the user wrote
   * @return the place; empty when the reply is a question, runs over a line or {@link #MAX_WORDS}
   *     words, or names no place
   */
  public static Optional<String> placeIn(final String reply) {
    final String text = reply.strip().replace('\u2019', '\'');
    if (text.contains("?") || text.contains("\n")) return Optional.empty();
    final String place =
        REPLY_LEAD.matcher(TRAILING_MARKS.matcher(text).replaceFirst("")).replaceFirst("").strip();
    if (place.length() > MAX_PLACE
        || place.split("\\s+").length > MAX_WORDS
        || !HAS_A_LETTER.matcher(place).find()
        || meansTheUser(place)) {
      return Optional.empty();
    }
    return Optional.of(place);
  }

  /**
   * A search query with "near me" and its like replaced by the place.
   *
   * @param query the query
   * @param place the user's place
   * @return the query naming the place; unchanged when it points at no place of the user's
   */
  public static String nearMe(final String query, final String place) {
    return NEAR_ME.matcher(query).replaceAll(Matcher.quoteReplacement("near " + place));
  }
}
