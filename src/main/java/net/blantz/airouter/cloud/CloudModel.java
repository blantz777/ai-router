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

import org.jspecify.annotations.Nullable;

/**
 * A cloud chat provider the router holds a key for, as a {@link CloudChain} uses it: by a short key
 * in a chain's setting ({@code groq}, {@code openrouter:<model>}), with the provider's own model
 * unless the chain names another.
 */
public interface CloudModel {

  /**
   * The provider's name in settings and chains.
   *
   * @return the key, lower case (e.g. {@code groq})
   */
  String key();

  /**
   * The provider's name for people ("Second opinion from …").
   *
   * @return the label
   */
  String label();

  /**
   * The name the provider's calls are logged under by the {@link CloudGate}.
   *
   * @return the cloud-chat provider name (e.g. {@code "Groq API"})
   */
  String providerName();

  /**
   * The model used when a chain names none.
   *
   * @return the provider's configured model
   */
  String model();

  /**
   * Whether the provider has a key.
   *
   * @return {@code true} when calls can be made
   */
  boolean isEnabled();

  /**
   * Answers a prompt as the provider's "brainiac" does.
   *
   * @param model the model, or {@code null} for {@link #model()}
   * @param prompt the user's message
   * @param sid the session whose history goes with it and takes the turn, or {@code null} for a
   *     fresh answer without history
   * @return the answer
   */
  String generate(@Nullable String model, String prompt, @Nullable String sid);

  /**
   * Runs one instruction (a fact-check, a rewrite) with its own system prompt and no history.
   *
   * @param model the model, or {@code null} for {@link #model()}
   * @param system the system prompt
   * @param prompt the user prompt
   * @param maxTokens the most tokens the reply may take (reasoning included)
   * @return the reply
   */
  String instruct(@Nullable String model, String system, String prompt, int maxTokens);
}
