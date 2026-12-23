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
}
