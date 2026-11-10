package com.lantz.airouter.config;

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
