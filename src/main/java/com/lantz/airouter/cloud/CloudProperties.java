package com.lantz.airouter.cloud;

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
