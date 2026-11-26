package com.lantz.airouter.config;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.stream.Stream;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.ViewControllerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Wiring for Spock, the chat web app, since it moved to its own service ({@code
 * cluster.spock.url}): its pages call this router's OpenAI-compatible API from another origin, so
 * {@code /v1/**} allows that origin (CORS); and the old {@code /chat} address redirects there so
 * bookmarks keep working. Spock is also served over HTTPS through the NAS's reverse proxy ({@code
 * cluster.spock.public-url}), so that origin is allowed too; and {@code /v1/**} answers carry
 * {@code X-Accel-Buffering: no}, so that proxy (nginx) passes streamed answers on as they come
 * instead of buffering them.
 */
@Configuration
public class SpockWebConfig implements WebMvcConfigurer {

  private final String spockUrl;
  private final String spockPublicUrl;

  /**
   * Creates the configuration.
   *
   * @param spockUrl Spock's base URL ({@code cluster.spock.url})
   * @param spockPublicUrl Spock's HTTPS URL through the reverse proxy ({@code
   *     cluster.spock.public-url}); blank for none
   */
  @Autowired
  public SpockWebConfig(
      @Value("${cluster.spock.url}") final String spockUrl,
      @Value("${cluster.spock.public-url:}") final String spockPublicUrl) {
    this.spockUrl = trim(spockUrl);
    this.spockPublicUrl = trim(spockPublicUrl);
  }

  private static String trim(final String url) {
    return url == null ? "" : url.strip().replaceAll("/+$", "");
  }

  @Override
  public void addCorsMappings(final CorsRegistry registry) {
    registry
        .addMapping("/v1/**")
        .allowedOrigins(
            Stream.of(spockUrl, spockPublicUrl).filter(u -> !u.isEmpty()).toArray(String[]::new))
        .allowedMethods("GET", "POST", "OPTIONS")
        .allowedHeaders("*")
        .maxAge(3600);
  }

  @Override
  public void addInterceptors(final InterceptorRegistry registry) {
    registry
        .addInterceptor(
            new HandlerInterceptor() {
              @Override
              public boolean preHandle(
                  final HttpServletRequest request,
                  final HttpServletResponse response,
                  final Object handler) {
                response.setHeader("X-Accel-Buffering", "no");
                return true;
              }
            })
        .addPathPatterns("/v1/**");
  }

  @Override
  public void addViewControllers(final ViewControllerRegistry registry) {
    registry.addRedirectViewController("/chat", spockUrl + "/");
    registry.addRedirectViewController("/chat/", spockUrl + "/");
    registry.addRedirectViewController("/chat/index.html", spockUrl + "/");
  }
}
