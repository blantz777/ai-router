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

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The three directly-selectable cloud provider routes, as {@link RouteHandler} beans. The calls
 * stay lambdas (not method references, which would dereference the provider at creation): a missing
 * provider makes the route fail with its configuration message, not the bean.
 */
@Configuration
@SuppressWarnings("PMD.LambdaCanBeMethodReference")
public class CloudRouteHandlers {

  /**
   * {@code groq} → {@link GroqService}.
   *
   * @param groq the provider (may be {@code null})
   * @return the handler
   */
  @Bean
  public CloudRouteHandler groqRouteHandler(final GroqService groq) {
    return new CloudRouteHandler(
        Role.GROQ,
        "GroqService (direct)",
        "GROQ_API_KEY",
        () -> groq != null && groq.isEnabled(),
        (prompt, sid) -> groq.generate(prompt, sid));
  }

  /**
   * {@code gemini} → {@link GeminiCloudService}.
   *
   * @param gemini the provider (may be {@code null})
   * @return the handler
   */
  @Bean
  public CloudRouteHandler geminiRouteHandler(final GeminiCloudService gemini) {
    return new CloudRouteHandler(
        Role.GEMINI,
        "GeminiCloudService (direct)",
        "GEMINI_API_KEY",
        () -> gemini != null && gemini.isEnabled(),
        (prompt, sid) -> gemini.generate(prompt, sid));
  }

  /**
   * The {@code openrouter} alias → {@link OpenRouterService}.
   *
   * @param service the provider (may be {@code null})
   * @return the handler
   */
  @Bean
  public CloudRouteHandler openRouterRouteHandler(final OpenRouterService service) {
    return new CloudRouteHandler(
        Role.OPENROUTER,
        "OpenRouterService (direct)",
        "openrouter.api-key",
        () -> service != null && service.isEnabled(),
        (prompt, sid) -> service.generate(prompt, sid));
  }

  /**
   * {@code anthropic} → {@link AnthropicCloudService}.
   *
   * @param anthropic the provider (may be {@code null})
   * @return the handler
   */
  @Bean
  public CloudRouteHandler anthropicRouteHandler(final AnthropicCloudService anthropic) {
    return new CloudRouteHandler(
        Role.ANTHROPIC,
        "AnthropicCloudService (direct)",
        "ANTHROPIC_API_KEY",
        () -> anthropic != null && anthropic.isEnabled(),
        (prompt, sid) -> anthropic.generate(prompt, sid));
  }
}
