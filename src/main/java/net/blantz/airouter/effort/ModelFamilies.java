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

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Each Ollama model's family, as its node reports it ({@code /api/show} {@code details.family};
 * Ai-router#25): read by {@code BackendRegistry} when it discovers a model, so {@link
 * ReasoningEffort#takesLevels} knows a gpt-oss model by its family ({@code gptoss}) rather than by
 * its name. A model not seen yet (a cloud model, or before discovery) has no family.
 */
public final class ModelFamilies {

  /** gpt-oss's family name in Ollama. */
  public static final String GPT_OSS = "gptoss";

  private static final Map<String, String> BY_MODEL = new ConcurrentHashMap<>();

  private ModelFamilies() {}

  /**
   * Records a model's family.
   *
   * @param model the model's name
   * @param family its family, or blank when the node didn't say (recorded too, so it isn't asked
   *     again)
   */
  public static void record(final String model, final String family) {
    if (model != null) BY_MODEL.put(model, family == null ? "" : family.strip());
  }

  /**
   * A model's family, when its node has reported it.
   *
   * @param model the model's name, or {@code null}
   * @return the family, or empty
   */
  public static Optional<String> of(final String model) {
    return model == null
        ? Optional.empty()
        : Optional.ofNullable(BY_MODEL.get(model)).filter(f -> !f.isBlank());
  }

  /**
   * Whether a model's family has been read.
   *
   * @param model the model's name
   * @return whether it is known
   */
  public static boolean known(final String model) {
    return BY_MODEL.containsKey(model);
  }

  /** Forgets every family (tests). */
  static void clear() {
    BY_MODEL.clear();
  }
}
