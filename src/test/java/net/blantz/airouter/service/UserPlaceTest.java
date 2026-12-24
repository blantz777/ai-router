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

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import net.blantz.mcp.api.ToolDefinition;
import net.blantz.mcp.api.ToolParameter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("UserPlace")
class UserPlaceTest {

  private static final Instant NOW = Instant.parse("2026-12-24T12:00:00Z");

  /** A clock the test moves. */
  private static final class Hands extends Clock {
    private Instant now = NOW;

    @Override
    public Instant instant() {
      return now;
    }

    @Override
    public ZoneOffset getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(final java.time.ZoneId zone) {
      return this;
    }
  }

  private final Hands clock = new Hands();
  private final ObjectNode args = new ObjectMapper().createObjectNode().put("days", "2");

  private static ToolDefinition tool(final String... names) {
    return new ToolDefinition(
        "t",
        "A tool",
        List.of(names).stream().map(n -> new ToolParameter(n, "d")).toList(),
        p -> true,
        (a, k) -> null,
        "mcpsample");
  }

  @Test
  @DisplayName("the configured place stands until the conversation gives one, per session")
  void configuredThenGiven() {
    final UserPlace place = new UserPlace("  St. Louis ");
    assertEquals(Optional.of("St. Louis"), place.of("a"));
    place.remember("a", "Boston");
    assertEquals(Optional.of("Boston"), place.of("a"));
    assertEquals(Optional.of("St. Louis"), place.of("b"));
  }

  @Test
  @DisplayName("with nothing configured and nothing given there is no place")
  void none() {
    final UserPlace place = new UserPlace("   ");
    assertEquals(Optional.empty(), place.of("a"));
    place.remember("a", "Boston");
    assertEquals(Optional.of("Boston"), place.of("a"));
  }

  @Test
  @DisplayName("past the cap the place used longest ago goes first")
  void capOnPlaces() {
    final UserPlace place = new UserPlace("", clock, 2);
    place.remember("a", "A");
    place.remember("b", "B");
    assertEquals(Optional.of("A"), place.of("a")); // a is now the more recently used
    place.remember("c", "C");
    assertEquals(Optional.of("A"), place.of("a"));
    assertEquals(Optional.empty(), place.of("b"));
    assertEquals(Optional.of("C"), place.of("c"));
  }

  @Test
  @DisplayName("exactly the cap is kept")
  void atTheCap() {
    final UserPlace place = new UserPlace("", clock, 2);
    place.remember("a", "A");
    place.remember("b", "B");
    assertEquals(Optional.of("A"), place.of("a"));
    assertEquals(Optional.of("B"), place.of("b"));
  }

  @Test
  @DisplayName("past the cap the question asked first goes first, whatever was looked at since")
  void capOnQuestions() {
    final UserPlace place = new UserPlace("", clock, 2);
    place.ask("a", "t", args, "location", "q");
    place.ask("b", "t", args, "location", "q");
    assertTrue(place.asked("a"));
    place.ask("c", "t", args, "location", "q");
    assertFalse(place.asked("a"));
    assertTrue(place.asked("b"));
    assertTrue(place.asked("c"));
  }

  @Test
  @DisplayName("a held call is given back once, with what it was asked with")
  void heldCall() {
    final UserPlace place = new UserPlace("", clock, 5);
    assertFalse(place.asked("a"));
    assertEquals(Optional.empty(), place.take("a"));
    place.ask("a", "get_weather_forecast", args, "location", "coat today?");
    assertTrue(place.asked("a"));
    assertFalse(place.asked("b"));
    final UserPlace.Asked call = place.take("a").orElseThrow();
    assertEquals("get_weather_forecast", call.tool());
    assertSame(args, call.args());
    assertEquals("location", call.parameter());
    assertEquals("coat today?", call.question());
    assertEquals(NOW, call.at());
    assertFalse(place.asked("a"));
    assertEquals(Optional.empty(), place.take("a"));
  }

  @Test
  @DisplayName("a question waits ten minutes and no longer")
  void questionExpires() {
    final UserPlace place = new UserPlace("", clock, 5);
    place.ask("a", "t", args, "location", "q");
    place.ask("b", "t", args, "location", "q");
    clock.now = NOW.plus(UserPlace.ASK_FOR);
    assertTrue(place.asked("a"));
    assertTrue(place.take("a").isPresent());
    clock.now = NOW.plus(UserPlace.ASK_FOR).plus(Duration.ofMillis(1));
    assertFalse(place.asked("b"));
    assertEquals(Optional.empty(), place.take("b"));
    assertEquals(Duration.ofMinutes(10), UserPlace.ASK_FOR);
  }

  @Test
  @DisplayName("a tool's place parameter is the first one with a place's name, whatever its case")
  void parameter() {
    assertAll(
        () -> assertEquals(Optional.of("location"), UserPlace.parameter(tool("days", "location"))),
        () -> assertEquals(Optional.of("City"), UserPlace.parameter(tool("City", "place"))),
        () -> assertEquals(Optional.of("where"), UserPlace.parameter(tool("where"))),
        () -> assertEquals(Optional.of("address"), UserPlace.parameter(tool("q", "address"))),
        () -> assertEquals(Optional.empty(), UserPlace.parameter(tool("query", "relocation"))),
        () -> assertEquals(Optional.empty(), UserPlace.parameter(tool())));
  }

  @Test
  @DisplayName("words for where the user is, or for nothing, name no place")
  void meansTheUser() {
    assertAll(
        () -> assertTrue(UserPlace.meansTheUser("")),
        () -> assertTrue(UserPlace.meansTheUser("  ")),
        () -> assertTrue(UserPlace.meansTheUser("near me")),
        () -> assertTrue(UserPlace.meansTheUser("Around Me.")),
        () -> assertTrue(UserPlace.meansTheUser("here?")),
        () -> assertTrue(UserPlace.meansTheUser("in my area")),
        () -> assertTrue(UserPlace.meansTheUser("at home,")),
        () -> assertTrue(UserPlace.meansTheUser("my location")),
        () -> assertTrue(UserPlace.meansTheUser("the user\u2019s location")),
        () -> assertTrue(UserPlace.meansTheUser("where I am")),
        () -> assertTrue(UserPlace.meansTheUser("for today")),
        () -> assertTrue(UserPlace.meansTheUser("FOR  US")),
        // "around here" is known only whole: without its first word it would be "here" anyway,
        // "near here" likewise, so one that is not: "close to me".
        () -> assertTrue(UserPlace.meansTheUser("close to me")),
        () -> assertFalse(UserPlace.meansTheUser("Boston")),
        () -> assertFalse(UserPlace.meansTheUser("near Boston")),
        () -> assertFalse(UserPlace.meansTheUser("Home Depot")),
        () -> assertFalse(UserPlace.meansTheUser("Inverness")),
        () -> assertFalse(UserPlace.meansTheUser("me, Boston")));
  }

  @Test
  @DisplayName("a reply's place is what follows \"I'm in\"; a question or a long reply has none")
  void placeIn() {
    final String eight = "one two three four five six seven eight";
    assertAll(
        () -> assertEquals(Optional.of("Boston"), UserPlace.placeIn("Boston")),
        () -> assertEquals(Optional.of("boston"), UserPlace.placeIn("  boston!!  ")),
        () ->
            assertEquals(
                Optional.of("St. Louis, Missouri"),
                UserPlace.placeIn("I\u2019m in St. Louis, Missouri.")),
        () -> assertEquals(Optional.of("Lyon"), UserPlace.placeIn("We live near Lyon")),
        () -> assertEquals(Optional.of("Paris"), UserPlace.placeIn("in Paris")),
        () -> assertEquals(Optional.of("Paris"), UserPlace.placeIn("IT IS  AT  Paris")),
        () -> assertEquals(Optional.of("Reykjavik"), UserPlace.placeIn("I am Reykjavik")),
        () -> assertEquals(Optional.of("Inverness"), UserPlace.placeIn("Inverness")),
        () -> assertEquals(Optional.of(eight), UserPlace.placeIn(eight)),
        () -> assertEquals(Optional.empty(), UserPlace.placeIn(eight + " nine")),
        () -> assertEquals(Optional.of("a".repeat(80)), UserPlace.placeIn("a".repeat(80))),
        () -> assertEquals(Optional.empty(), UserPlace.placeIn("a".repeat(81))),
        () -> assertEquals(Optional.empty(), UserPlace.placeIn("why do you ask? Boston")),
        () -> assertEquals(Optional.empty(), UserPlace.placeIn("Boston\nand more")),
        () -> assertEquals(Optional.empty(), UserPlace.placeIn("12345")),
        () -> assertEquals(Optional.empty(), UserPlace.placeIn("I'm at home")),
        () -> assertEquals(Optional.empty(), UserPlace.placeIn("here")),
        () -> assertEquals(Optional.empty(), UserPlace.placeIn("  ")));
  }

  @Test
  @DisplayName("\"near me\" in a search becomes the place; a query without it is left alone")
  void nearMe() {
    assertAll(
        () -> assertEquals("pizza near Boston", UserPlace.nearMe("pizza near me", "Boston")),
        () ->
            assertEquals(
                "pizza near Boston open now",
                UserPlace.nearMe("pizza Around Here open now", "Boston")),
        () -> assertEquals("near Boston plumbers", UserPlace.nearMe("nearby plumbers", "Boston")),
        () ->
            assertEquals(
                "events near Boston", UserPlace.nearMe("events in my neighbourhood", "Boston")),
        () ->
            assertEquals(
                "events near Boston", UserPlace.nearMe("events in my neighborhood", "Boston")),
        () -> assertEquals("events near Boston", UserPlace.nearMe("events in my town", "Boston")),
        () -> assertEquals("events near Boston", UserPlace.nearMe("events in my city", "Boston")),
        () -> assertEquals("events near Boston", UserPlace.nearMe("events in my area", "Boston")),
        () -> assertEquals("shops near Boston", UserPlace.nearMe("shops close to me", "Boston")),
        () ->
            assertEquals("cafes near $1 \\ Cove", UserPlace.nearMe("cafes near me", "$1 \\ Cove")),
        () -> assertEquals("who is near metal", UserPlace.nearMe("who is near metal", "Boston")),
        () ->
            assertEquals("director of Arrival", UserPlace.nearMe("director of Arrival", "Boston")));
  }
}
