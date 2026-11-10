package com.lantz.airouter.service;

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
