package com.lantz.airouter.config;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

class SpockWebConfigTest {

  @RestController
  static class Echo {
    @PostMapping("/v1/chat/completions")
    String chat() {
      return "ok";
    }
  }

  @Test
  void spockOriginIsAllowedOnV1AndChatRedirects() throws Exception {
    MockMvc full =
        org.springframework.test.web.servlet.setup.MockMvcBuilders.webAppContextSetup(
                new org.springframework.web.context.support
                    .AnnotationConfigWebApplicationContext() {
                  {
                    register(Wiring.class);
                    setServletContext(new org.springframework.mock.web.MockServletContext());
                    refresh();
                  }
                })
            .build();

    full.perform(
            options("/v1/chat/completions")
                .header("Origin", "http://spock:8083")
                .header("Access-Control-Request-Method", "POST"))
        .andExpect(status().isOk())
        .andExpect(header().string("Access-Control-Allow-Origin", "http://spock:8083"));
    full.perform(
            options("/v1/chat/completions")
                .header("Origin", "https://nas:8443")
                .header("Access-Control-Request-Method", "POST"))
        .andExpect(status().isOk())
        .andExpect(header().string("Access-Control-Allow-Origin", "https://nas:8443"));
    full.perform(post("/v1/chat/completions").header("Origin", "https://nas:8443"))
        .andExpect(status().isOk())
        .andExpect(header().string("X-Accel-Buffering", "no"));
    full.perform(
            options("/v1/chat/completions")
                .header("Origin", "http://evil.example")
                .header("Access-Control-Request-Method", "POST"))
        .andExpect(status().isForbidden());
    full.perform(get("/chat")).andExpect(redirectedUrl("http://spock:8083/"));
    full.perform(get("/chat/index.html")).andExpect(redirectedUrl("http://spock:8083/"));
  }

  @org.springframework.context.annotation.Configuration
  @org.springframework.web.servlet.config.annotation.EnableWebMvc
  static class Wiring {
    @org.springframework.context.annotation.Bean
    SpockWebConfig spockWebConfig() {
      return new SpockWebConfig("http://spock:8083", "https://nas:8443/");
    }

    @org.springframework.context.annotation.Bean
    Echo echo() {
      return new Echo();
    }
  }
}
