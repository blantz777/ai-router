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
package net.blantz.airouter.effort;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Locale;
import org.jspecify.annotations.Nullable;

/**
 * Reasoning effort for gpt-oss (Ai-router#5): {@code low}, {@code medium} or {@code high}, what
 * Ollama takes as {@code think} for gpt-oss models, which can't turn reasoning off. A client's own
 * setting is read from its request body ({@link #fromRequest}) and held for the request's thread
 * ({@link #during}), where {@link ThinkEffortHttpClient} puts it into the gpt-oss calls the request
 * makes; without one, the role's {@code effort} applies.
 */
public final class ReasoningEffort {

  /** The levels gpt-oss takes. */
  public static final String LOW = "low";

  /** The middle level, gpt-oss's own default. */
  public static final String MEDIUM = "medium";

  /** The most reasoning. */
  public static final String HIGH = "high";

  private static final ThreadLocal<String> CURRENT = new ThreadLocal<>();

  private ReasoningEffort() {}

  /**
   * A level from any client's wording: OpenAI's {@code none}/{@code minimal}/{@code low}, {@code
   * medium}, {@code high}, Anthropic's {@code xhigh}/{@code max}.
   *
   * @param value the client's value, or {@code null}
   * @return the level, or {@code null} when it isn't one
   */
  public static @Nullable String normalize(final @Nullable String value) {
    if (value == null) {
      return null;
    }
    return switch (value.strip().toLowerCase(Locale.ROOT)) {
      case "none", "minimal", "low" -> LOW;
      case MEDIUM -> MEDIUM;
      case "high", "xhigh", "max" -> HIGH;
      default -> null;
    };
  }

  /**
   * The level a thinking budget in tokens asks for: none or under 4096 is low, under 16384 medium,
   * more high; a negative budget (Gemini's "dynamic") asks for none in particular.
   *
   * @param tokens the budget
   * @return the level, or {@code null}
   */
  static @Nullable String ofBudget(final long tokens) {
    if (tokens < 0) {
      return null;
    }
    return tokens < 4096 ? LOW : tokens < 16_384 ? MEDIUM : HIGH;
  }

  /**
   * The effort a client asked for in its request body, whatever its protocol: OpenAI {@code
   * reasoning_effort} (or the Responses API's {@code reasoning.effort}), Anthropic {@code
   * output_config.effort} or {@code thinking} (disabled, or a token budget), Gemini {@code
   * generationConfig.thinkingConfig} ({@code thinkingLevel} or {@code thinkingBudget}), Ollama
   * {@code think} (a level, or {@code false}).
   *
   * @param body the request body, or {@code null}
   * @return the level, or {@code null} when it asks for none
   */
  public static @Nullable String fromRequest(final @Nullable JsonNode body) {
    if (body == null || !body.isObject()) {
      return null;
    }
    String level = normalize(text(body.path("reasoning_effort")));
    if (level == null) {
      level = normalize(text(body.path("reasoning").path("effort")));
    }
    if (level == null) {
      level = normalize(text(body.path("output_config").path("effort")));
    }
    if (level == null) {
      level = anthropicThinking(body.path("thinking"));
    }
    if (level == null) {
      level = geminiThinking(body.path("generationConfig").path("thinkingConfig"));
    }
    if (level == null) {
      level = ollamaThink(body.path("think"));
    }
    return level;
  }

  private static @Nullable String anthropicThinking(final JsonNode thinking) {
    final String type = text(thinking.path("type"));
    if ("disabled".equals(type)) {
      return LOW;
    }
    return "enabled".equals(type) && thinking.path("budget_tokens").isNumber()
        ? ofBudget(thinking.path("budget_tokens").asLong())
        : null;
  }

  private static @Nullable String geminiThinking(final JsonNode config) {
    final String level = normalize(text(config.path("thinkingLevel")));
    if (level != null) {
      return level;
    }
    return config.path("thinkingBudget").isNumber()
        ? ofBudget(config.path("thinkingBudget").asLong())
        : null;
  }

  private static @Nullable String ollamaThink(final JsonNode think) {
    if (think.isBoolean()) {
      return think.asBoolean() ? null : LOW;
    }
    return normalize(text(think));
  }

  private static @Nullable String text(final JsonNode node) {
    return node.isTextual() ? node.asText() : null;
  }

  /**
   * Runs work with an effort held for this thread, then lets it go.
   *
   * @param effort the level, or {@code null} for the roles' own
   * @param work what runs
   */
  public static void during(final @Nullable String effort, final Runnable work) {
    final String before = CURRENT.get();
    CURRENT.set(effort);
    try {
      work.run();
    } finally {
      if (before == null) {
        CURRENT.remove();
      } else {
        CURRENT.set(before);
      }
    }
  }

  /**
   * The effort held for this thread.
   *
   * @return the level, or {@code null}
   */
  public static String current() {
    return CURRENT.get();
  }

  /**
   * Whether a model takes an effort level as {@code think} (gpt-oss); other models take only a
   * Boolean. Known by the family its node reports ({@link ModelFamilies}, Ai-router#25), so a
   * gpt-oss model under another name counts and a name that merely contains "gpt-oss" doesn't; a
   * model whose family hasn't been read (before discovery, a cloud model) falls back to its name.
   *
   * @param model the model's name, or {@code null}
   * @return whether it does
   */
  public static boolean takesLevels(final String model) {
    return model != null
        && ModelFamilies.of(model)
            .map(ModelFamilies.GPT_OSS::equals)
            .orElseGet(() -> model.toLowerCase(Locale.ROOT).contains("gpt-oss"));
  }
}
