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
package net.blantz.airouter.config;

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
