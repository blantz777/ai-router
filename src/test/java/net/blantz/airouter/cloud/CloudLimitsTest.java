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
package net.blantz.airouter.cloud;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import net.blantz.airouter.cloud.CloudGateTest.MutableClock;
import net.blantz.cloudchat.CloudChatException;
import net.blantz.cloudchat.RateLimit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("CloudLimits")
class CloudLimitsTest {

  private static final Instant NOW = Instant.parse("2026-12-27T12:00:00Z");
  private static final String P = "Groq API";

  private final MutableClock clock = new MutableClock(NOW);
  private final CloudProperties.Cooldown cooldown = new CloudProperties.Cooldown();
  private final CloudLimits limits = new CloudLimits(cooldown, clock);

  private static CloudChatException error(final int status, final String message) {
    return new CloudChatException(message, status, null);
  }

  private static CloudChatException error(
      final int status, final String message, final RateLimit limit) {
    return new CloudChatException(message, status, limit, null);
  }

  private static RateLimit retryAfter(final long seconds) {
    return new RateLimit(Duration.ofSeconds(seconds), Map.of());
  }

  private Duration parkedFor(final String model) {
    final CloudLimits.Parked parked = limits.parked(P, model);
    assertNotNull(parked, model + " is parked");
    return Duration.between(NOW, parked.until());
  }

  @Test
  @DisplayName("the defaults: a busy minute, a daily hour, an error minute, a refused hour, a day")
  void defaults() {
    assertAll(
        () -> assertEquals(Duration.ofMinutes(1), cooldown.getBusy()),
        () -> assertEquals(Duration.ofHours(1), cooldown.getDaily()),
        () -> assertEquals(Duration.ofMinutes(1), cooldown.getError()),
        () -> assertEquals(Duration.ofHours(1), cooldown.getRefused()),
        () -> assertEquals(Duration.ofHours(24), cooldown.getGone()));
  }

  @Test
  @DisplayName(
      "429: the wait the reply asked for, else the reset of its requests, else by its words")
  void tooMany() {
    cooldown.setBusy(Duration.ofSeconds(70));
    cooldown.setDaily(Duration.ofMinutes(50));
    limits.failed(P, "asked", error(429, "slow down", retryAfter(5)));
    limits.failed(
        P,
        "reset",
        error(
            429, "slow down", new RateLimit(null, Map.of("x-ratelimit-reset-requests", "14m24s"))));
    limits.failed(P, "busy", error(429, "temporarily rate-limited upstream"));
    limits.failed(P, "rpd", error(429, "Rate limit reached on requests per day (RPD)"));
    limits.failed(P, "free", error(429, "Rate limit exceeded: free-models-per-day"));
    limits.failed(P, "daily", error(429, "Your DAILY quota is used"));
    limits.failed(P, "tpd", error(429, "limit hit: TPD"));
    limits.failed(P, "nothing", error(429, null));
    limits.failed(P, "both", error(429, "per day", retryAfter(800)));

    assertAll(
        () -> assertEquals(Duration.ofSeconds(5), parkedFor("asked")),
        () -> assertEquals(Duration.ofSeconds(864), parkedFor("reset")),
        () -> assertEquals(Duration.ofSeconds(70), parkedFor("busy")),
        () -> assertEquals("busy", limits.parked(P, "busy").why()),
        () -> assertEquals(Duration.ofMinutes(50), parkedFor("rpd")),
        () -> assertEquals("daily limit", limits.parked(P, "rpd").why()),
        () -> assertEquals(Duration.ofMinutes(50), parkedFor("free")),
        () -> assertEquals(Duration.ofMinutes(50), parkedFor("daily")),
        () -> assertEquals(Duration.ofMinutes(50), parkedFor("tpd")),
        () -> assertEquals(Duration.ofSeconds(70), parkedFor("nothing")),
        () -> assertEquals(Duration.ofSeconds(800), parkedFor("both")),
        () -> assertNull(limits.parked(P, "another"), "only the model that failed"));
  }

  @Test
  @DisplayName("a wait is never under a second nor over a day")
  void clamped() {
    limits.failed(P, "short", error(429, "x", retryAfter(0)));
    limits.failed(P, "long", error(429, "x", retryAfter(200_000)));
    limits.failed(P, "second", error(429, "x", retryAfter(1)));
    limits.failed(P, "day", error(429, "x", retryAfter(86_400)));
    assertAll(
        () -> assertEquals(Duration.ofSeconds(1), parkedFor("short")),
        () -> assertEquals(Duration.ofHours(24), parkedFor("long")),
        () -> assertEquals(Duration.ofSeconds(1), parkedFor("second")),
        () -> assertEquals(Duration.ofHours(24), parkedFor("day")));
  }

  @Test
  @DisplayName("no credit and a refused key park the whole provider; a missing model only itself")
  void wholeProvider() {
    cooldown.setRefused(Duration.ofMinutes(30));
    cooldown.setGone(Duration.ofHours(5));

    limits.failed(P, "m", error(404, "no such model"));
    assertEquals(Duration.ofHours(5), parkedFor("m"));
    assertEquals("HTTP 404: no such model", limits.parked(P, "m").why());
    assertNull(limits.parked(P, "other"));

    limits.failed("A", "m", error(402, "pay"));
    limits.failed("B", "m", error(401, "bad key"));
    limits.failed("C", "m", error(403, "forbidden"));
    assertAll(
        () -> assertEquals("*", limits.parked("A", "any").model()),
        () -> assertEquals("HTTP 402: no credit", limits.parked("A", null).why()),
        () -> assertEquals(NOW.plus(Duration.ofHours(5)), limits.parked("A", "x").until()),
        () -> assertEquals("HTTP 401: key refused", limits.parked("B", "x").why()),
        () -> assertEquals(NOW.plus(Duration.ofMinutes(30)), limits.parked("B", "x").until()),
        () -> assertEquals("HTTP 403: key refused", limits.parked("C", "x").why()),
        () -> assertNull(limits.parked("D", "m"), "another provider"));
  }

  @Test
  @DisplayName("a server error or no answer parks the model briefly; a bad request parks nothing")
  void errors() {
    cooldown.setError(Duration.ofSeconds(45));
    limits.failed(P, "five", error(500, "boom"));
    limits.failed(P, "gateway", error(502, "bad gateway"));
    limits.failed(P, "silent", error(0, "no first token after 20s"));
    limits.failed(P, "bad", error(400, "max_tokens too large"));
    limits.failed(P, "teapot", error(499, "client closed"));
    assertAll(
        () -> assertEquals(Duration.ofSeconds(45), parkedFor("five")),
        () -> assertEquals("HTTP 500", limits.parked(P, "five").why()),
        () -> assertEquals(Duration.ofSeconds(45), parkedFor("gateway")),
        () -> assertEquals("no answer", limits.parked(P, "silent").why()),
        () -> assertNull(limits.parked(P, "bad")),
        () -> assertNull(limits.parked(P, "teapot")));
  }

  @Test
  @DisplayName("a park ends by the clock, and an answer ends it at once")
  void ends() {
    limits.failed(P, "m", error(429, "x", retryAfter(60)));
    clock.advance(Duration.ofSeconds(59));
    assertNotNull(limits.parked(P, "m"));
    clock.advance(Duration.ofSeconds(1));
    assertNull(limits.parked(P, "m"), "until is the first moment it may be called");
    assertTrue(limits.parked().isEmpty());

    limits.failed(P, "m", error(429, "x", retryAfter(60)));
    limits.failed(P, "other", error(429, "x", retryAfter(60)));
    limits.succeeded(P, "m", RateLimit.NONE);
    assertNull(limits.parked(P, "m"));
    assertNotNull(limits.parked(P, "other"), "an answer clears only its own model");
  }

  @Test
  @DisplayName("an answer that reports no requests left parks the model until they are back")
  void noRequestsLeft() {
    cooldown.setBusy(Duration.ofSeconds(90));
    limits.succeeded(
        P,
        "spent",
        new RateLimit(
            null,
            Map.of("x-ratelimit-remaining-requests", "0", "x-ratelimit-reset-requests", "5m")));
    limits.succeeded(
        P, "unsaid", new RateLimit(null, Map.of("x-ratelimit-remaining-requests", "0")));
    limits.succeeded(P, "one", new RateLimit(null, Map.of("x-ratelimit-remaining-requests", "1")));
    assertAll(
        () -> assertEquals(Duration.ofMinutes(5), parkedFor("spent")),
        () -> assertEquals("no requests left", limits.parked(P, "spent").why()),
        () -> assertEquals(Duration.ofSeconds(90), parkedFor("unsaid")),
        () -> assertNull(limits.parked(P, "one")));
  }

  @Test
  @DisplayName("parked() lists what is parked now, soonest back first; a model may be unnamed")
  void listed() {
    limits.failed(P, "late", error(429, "x", retryAfter(300)));
    limits.failed(P, null, error(500, "boom"));
    limits.failed("Other API", "m", error(402, "pay"));
    limits.failed(P, "gone", error(429, "x", retryAfter(10)));
    clock.advance(Duration.ofSeconds(10));

    final List<CloudLimits.Parked> parked = limits.parked();
    assertEquals(List.of("", "late", "*"), parked.stream().map(CloudLimits.Parked::model).toList());
    assertEquals(P, parked.get(0).provider());
    assertNotNull(limits.parked(P, null), "an unnamed model is its own entry");
    assertNotNull(limits.parked(P, ""));
  }
}
