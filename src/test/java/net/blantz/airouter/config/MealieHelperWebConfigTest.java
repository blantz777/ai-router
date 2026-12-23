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

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.mock.web.MockServletContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

class MealieHelperWebConfigTest {

  @Test
  void oldMealiePathsRedirectToTheRecipeHelper() throws Exception {
    AnnotationConfigWebApplicationContext context = new AnnotationConfigWebApplicationContext();
    context.register(Wiring.class);
    context.setServletContext(new MockServletContext());
    context.refresh();
    MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).build();

    mvc.perform(get("/mealie")).andExpect(redirectedUrl("http://helper:8084/"));
    mvc.perform(get("/mealie/")).andExpect(redirectedUrl("http://helper:8084/"));
    mvc.perform(get("/mealie/index.html")).andExpect(redirectedUrl("http://helper:8084/"));
    context.close();
  }

  @Configuration
  @EnableWebMvc
  static class Wiring {
    @Bean
    MealieHelperWebConfig mealieHelperWebConfig() {
      return new MealieHelperWebConfig("http://helper:8084/");
    }
  }
}
