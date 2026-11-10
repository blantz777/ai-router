package com.lantz.airouter.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.ViewControllerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Redirects the old {@code /mealie} page address to the Recipe Helper, which moved to its own
 * service ({@code cluster.mealie-helper.url}), so bookmarks and home-screen icons keep working.
 *
 * <p>No CORS entry is needed: the page only calls its own service's {@code /api}; that service
 * calls the router's {@code /v1} endpoints from its backend, not from the browser.
 */
@Configuration
public class MealieHelperWebConfig implements WebMvcConfigurer {

  private final String mealieHelperUrl;

  /**
   * Creates the configuration.
   *
   * @param mealieHelperUrl the Recipe Helper's base URL ({@code cluster.mealie-helper.url})
   */
  public MealieHelperWebConfig(
      @Value("${cluster.mealie-helper.url}") final String mealieHelperUrl) {
    this.mealieHelperUrl = mealieHelperUrl.replaceAll("/+$", "");
  }

  @Override
  public void addViewControllers(final ViewControllerRegistry registry) {
    registry.addRedirectViewController("/mealie", mealieHelperUrl + "/");
    registry.addRedirectViewController("/mealie/", mealieHelperUrl + "/");
    registry.addRedirectViewController("/mealie/index.html", mealieHelperUrl + "/");
  }
}
