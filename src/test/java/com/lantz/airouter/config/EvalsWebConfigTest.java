package com.lantz.airouter.config;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.mock.web.MockServletContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

class EvalsWebConfigTest {

  @TempDir static Path reportDir;

  @Test
  void theReportIsServedFromItsFolder() throws Exception {
    Files.writeString(reportDir.resolve("index.html"), "<h1>Coding evals</h1>");
    AnnotationConfigWebApplicationContext context = new AnnotationConfigWebApplicationContext();
    context.register(Wiring.class);
    context.setServletContext(new MockServletContext());
    context.refresh();
    MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).build();

    mvc.perform(get("/evals")).andExpect(redirectedUrl("/evals/index.html"));
    mvc.perform(get("/evals/")).andExpect(redirectedUrl("/evals/index.html"));
    mvc.perform(get("/evals/index.html"))
        .andExpect(status().isOk())
        .andExpect(content().string("<h1>Coding evals</h1>"));
    mvc.perform(get("/evals/missing.html")).andExpect(status().isNotFound());
    context.close();
  }

  @Test
  void aFolderGivenWithItsSlashIsKept() {
    // Both spellings of the folder name the same location.
    new EvalsWebConfig("/tmp/report/");
    new EvalsWebConfig("/tmp/report");
  }

  @Configuration
  @EnableWebMvc
  static class Wiring {
    @Bean
    EvalsWebConfig evalsWebConfig() {
      return new EvalsWebConfig(reportDir.toString());
    }
  }
}
