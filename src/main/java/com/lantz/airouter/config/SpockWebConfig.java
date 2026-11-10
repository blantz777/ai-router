package com.lantz.airouter.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.ViewControllerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Wiring for Spock, the chat web app, since it moved to its own service ({@code
 * cluster.spock.url}): its pages call this router's OpenAI-compatible API from another origin, so
 * {@code /v1/**} allows that origin (CORS); and the old {@code /chat} address redirects there so
 * bookmarks keep working.
 */
@Configuration
public class SpockWebConfig implements WebMvcConfigurer {

  private final String spockUrl;

  /**
   * Creates the configuration.
   *
   * @param spockUrl Spock's base URL ({@code cluster.spock.url})
   */
  public SpockWebConfig(@Value("${cluster.spock.url}") final String spockUrl) {
    this.spockUrl = spockUrl.replaceAll("/+$", "");
  }

  @Override
  public void addCorsMappings(final CorsRegistry registry) {
    registry
        .addMapping("/v1/**")
        .allowedOrigins(spockUrl)
        .allowedMethods("GET", "POST", "OPTIONS")
        .allowedHeaders("*")
        .maxAge(3600);
  }

  @Override
  public void addViewControllers(final ViewControllerRegistry registry) {
    registry.addRedirectViewController("/chat", spockUrl + "/");
    registry.addRedirectViewController("/chat/", spockUrl + "/");
    registry.addRedirectViewController("/chat/index.html", spockUrl + "/");
  }
}
