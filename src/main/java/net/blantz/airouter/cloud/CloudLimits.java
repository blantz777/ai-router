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

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import net.blantz.cloudchat.CloudChatException;
import net.blantz.cloudchat.RateLimit;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Which cloud models are parked, and until when. Every gated call reports here: a failure parks the
 * model (or, for a refused key or a spent balance, the whole provider) for as long as the reply
 * asked ({@code Retry-After}, {@code x-ratelimit-reset-requests}) or, when it didn't say, for a
 * time that fits the failure ({@code cluster.cloud.cooldown.*}); a reply that reports no requests
 * left parks the model until they are back; any other reply clears the model's park. A {@link
 * CloudChain} skips what is parked. Kept in memory only: a restart starts clean.
 */
public class CloudLimits {

  private static final Logger log = LoggerFactory.getLogger(CloudLimits.class);

  private static final Duration SHORTEST = Duration.ofSeconds(1);
  private static final Duration LONGEST = Duration.ofHours(24);
  private static final String REQUESTS = "requests";
  private static final String WHOLE = "*";
  private static final int TOO_MANY = 429;
  private static final int NO_CREDIT = 402;
  private static final int NO_KEY = 401;
  private static final int FORBIDDEN = 403;
  private static final int NOT_FOUND = 404;
  private static final int SERVER_ERROR = 500;

  /** A provider's own words for a limit counted by the day. */
  private static final Pattern DAILY =
      Pattern.compile("per.?day|daily|\\bRPD\\b|\\bTPD\\b", Pattern.CASE_INSENSITIVE);

  /**
   * A parked model or provider.
   *
   * @param provider the provider's name, as the gate logs it
   * @param model the model, or {@code *} for every model of the provider
   * @param until when it may be called again
   * @param why what parked it
   */
  public record Parked(String provider, String model, Instant until, String why) {}

  private final CloudProperties.Cooldown cooldown;
  private final Clock clock;
  private final Map<String, Parked> parked = new ConcurrentHashMap<>();

  CloudLimits(final CloudProperties.Cooldown cooldown, final Clock clock) {
    this.cooldown = cooldown;
    this.clock = clock;
  }

  /**
   * Whether a model is parked now, by itself or with its whole provider.
   *
   * @param provider the provider's name
   * @param model the model
   * @return what parks it, or {@code null} when it may be called
   */
  public @Nullable Parked parked(final String provider, final @Nullable String model) {
    final Parked whole = current(key(provider, WHOLE));
    return whole != null ? whole : current(key(provider, model));
  }

  /**
   * Everything parked now, soonest back first.
   *
   * @return the parked models and providers
   */
  public List<Parked> parked() {
    final List<Parked> now = new ArrayList<>();
    for (final String key : List.copyOf(parked.keySet())) {
      final Parked one = current(key);
      if (one != null) now.add(one);
    }
    now.sort(Comparator.comparing(Parked::until));
    return now;
  }

  /** A reply came back: the model is fine, unless it says its requests are used up. */
  void succeeded(final String provider, final @Nullable String model, final RateLimit limit) {
    final Long left = limit.remaining(REQUESTS);
    if (left != null && left == 0) {
      park(provider, name(model), wait(limit, cooldown.getBusy()), "no requests left");
    } else {
      parked.remove(key(provider, model));
    }
  }

  /** A call failed: park the model or the provider when the failure says more calls won't help. */
  void failed(final String provider, final @Nullable String model, final CloudChatException e) {
    final int status = e.status();
    final String why = "HTTP " + status;
    if (status == TOO_MANY) {
      final boolean daily = DAILY.matcher(String.valueOf(e.getMessage())).find();
      final Duration unsaid = daily ? cooldown.getDaily() : cooldown.getBusy();
      park(provider, name(model), wait(e.rateLimit(), unsaid), daily ? "daily limit" : "busy");
    } else if (status == NO_CREDIT) {
      park(provider, WHOLE, cooldown.getGone(), why + ": no credit");
    } else if (status == NO_KEY || status == FORBIDDEN) {
      park(provider, WHOLE, cooldown.getRefused(), why + ": key refused");
    } else if (status == NOT_FOUND) {
      park(provider, name(model), cooldown.getGone(), why + ": no such model");
    } else if (status == 0 || status >= SERVER_ERROR) {
      park(provider, name(model), cooldown.getError(), status == 0 ? "no answer" : why);
    }
    // Any other status is the request's own fault: the next request may be fine.
  }

  /** The wait a reply asked for, or {@code unsaid} when it didn't say. */
  private static Duration wait(final RateLimit limit, final Duration unsaid) {
    final Duration asked = limit.retryAfter() != null ? limit.retryAfter() : limit.reset(REQUESTS);
    return asked == null ? unsaid : asked;
  }

  private void park(
      final String provider, final String model, final Duration wait, final String why) {
    final Duration kept =
        wait.compareTo(SHORTEST) < 0 ? SHORTEST : wait.compareTo(LONGEST) > 0 ? LONGEST : wait;
    final Parked one = new Parked(provider, model, clock.instant().plus(kept), why);
    parked.put(key(provider, model), one);
    log.info("CloudLimits: parked {} model={} for {} — {}", provider, model, kept, why);
  }

  private @Nullable Parked current(final String key) {
    final Parked one = parked.get(key);
    if (one != null && !one.until().isAfter(clock.instant())) {
      parked.remove(key, one);
      return null;
    }
    return one;
  }

  private static String name(final @Nullable String model) {
    return model == null ? "" : model;
  }

  private static String key(final String provider, final @Nullable String model) {
    return provider + '\n' + name(model);
  }
}
