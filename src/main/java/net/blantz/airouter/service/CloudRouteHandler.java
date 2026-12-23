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

import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import net.blantz.airouter.cloud.CloudGate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@code groq} / {@code gemini} / {@code anthropic}: a directly-selected cloud provider, bypassing
 * the {@code brainiac} provider switch. Fails when the provider is not configured (see {@link
 * CloudRouteHandlers}).
 */
public class CloudRouteHandler implements RouteHandler {

  private static final Logger log = LoggerFactory.getLogger(CloudRouteHandler.class);

  private final Role role;
  private final String label;
  private final String apiKeyName;
  private final BooleanSupplier enabled;
  private final BiFunction<String, String, String> generate;

  /**
   * Creates the handler.
   *
   * @param role the provider's role
   * @param label the provider's name in the dispatch log
   * @param apiKeyName the setting that enables it, for the error message
   * @param enabled whether the provider is configured
   * @param generate the provider's {@code generate(prompt, sid)}
   */
  public CloudRouteHandler(
      final Role role,
      final String label,
      final String apiKeyName,
      final BooleanSupplier enabled,
      final BiFunction<String, String, String> generate) {
    this.role = role;
    this.label = label;
    this.apiKeyName = apiKeyName;
    this.enabled = enabled;
    this.generate = generate;
  }

  @Override
  public Role role() {
    return role;
  }

  @Override
  public String label() {
    return label;
  }

  /**
   * Answers with the provider.
   *
   * @throws IllegalStateException when the provider is not configured
   */
  @Override
  public String answer(final RouteDecision decision, final String sid, final String prompt) {
    if (!enabled.getAsBoolean()) {
      log.warn("Dispatch: '{}' model requested but disabled session={}", role.key(), sid);
      throw new IllegalStateException(
          "The '"
              + role.key()
              + "' model requires "
              + apiKeyName
              + " to be configured on the router.");
    }
    return CloudGate.because("requested", () -> generate.apply(prompt, sid));
  }
}
