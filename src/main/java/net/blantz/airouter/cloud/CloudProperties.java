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

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** {@code cluster.cloud.*}: whether chat may leave the LAN, the daily budget and the call log. */
@Data
@ConfigurationProperties("cluster.cloud")
public class CloudProperties {

  /**
   * The privacy switch. {@code false} (the default): no prompt goes to a model outside the LAN;
   * calls to LAN and loopback hosts are unaffected.
   */
  private boolean enabled;

  /** Spending cap per local calendar day, in US dollars; {@code 0} or less means no cap. */
  private double dailyBudgetUsd = 2.0;

  /** One JSON line per cloud call (no prompt or answer text); also restores today's spend. */
  private String logFile = System.getProperty("user.home") + "/ai-env/router/cloud-calls.jsonl";

  /**
   * Price per million tokens as {@code "input,output"} in US dollars, by model name; the longest
   * key that starts the model name wins.
   */
  private Map<String, String> prices = new LinkedHashMap<>();

  /** Price for a model with no {@link #prices} entry: high, so the cap errs on the safe side. */
  private String defaultPrice = "10,50";

  /**
   * Where a local brainiac answer that the verifier flags is sent for a second answer: {@code
   * anthropic}, {@code gemini}, {@code groq}, or {@code none}.
   */
  private String escalateTo = "anthropic";

  /**
   * The cloud providers that check a local brainiac answer, in order: a comma-separated chain of
   * {@code <provider>} or {@code <provider>:<model>} ({@code groq}, {@code
   * openrouter:nvidia/nemotron-3.5-super-vl:free}). The first one that has a key, is not parked and
   * has free quota left is asked; one that fails is followed by the next. Critic 1 on the LAN
   * checks when none answers.
   */
  private String verifyChain = "groq";

  /**
   * The cloud providers a flagged local answer is sent to for a second answer, as {@link
   * #verifyChain} is written; blank means {@link #escalateTo} alone.
   */
  private String escalateChain = "";

  /**
   * How long the first piece of a cloud answer may take before the provider is given up on (Groq,
   * Gemini and OpenRouter, which then answer as a stream); zero or less: no limit, only the
   * provider's own request timeout.
   */
  private Duration firstTokenTimeout = Duration.ofSeconds(20);

  /**
   * A free tier's allowance per local calendar day as {@code "requests,tokens"} ({@code 0}: not
   * counted), by {@code <provider>:<model>} with {@code *} for any run of characters ({@code
   * groq:*}, {@code openrouter:*:free}); the longest key that fits wins. The models that fit one
   * key share its allowance. A chain skips a model whose allowance is used.
   */
  private Map<String, String> limits = new LinkedHashMap<>();

  /** How long a model is left alone after a failure that did not say how long to wait. */
  private Cooldown cooldown = new Cooldown();

  /** {@code cluster.cloud.cooldown.*}. */
  @Data
  public static class Cooldown {

    /** After "too many requests" (429) with no wait given and no word of a daily limit. */
    private Duration busy = Duration.ofMinutes(1);

    /** After a 429 that names a daily limit, with no wait given. */
    private Duration daily = Duration.ofHours(1);

    /** After a server error (5xx), a timeout, no first token in time or a broken connection. */
    private Duration error = Duration.ofMinutes(1);

    /** After a refused key (401, 403): the whole provider. */
    private Duration refused = Duration.ofHours(1);

    /** After no credit (402: the whole provider) or a model the provider no longer has (404). */
    private Duration gone = Duration.ofHours(24);
  }
}
