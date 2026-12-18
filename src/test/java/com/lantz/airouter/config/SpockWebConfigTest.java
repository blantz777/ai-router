package com.lantz.airouter.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.config.annotation.CorsRegistry;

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
    // Proxy buffering is turned off for the stream, and the request still reaches its handler.
    full.perform(post("/v1/chat/completions").header("Origin", "https://nas:8443"))
        .andExpect(status().isOk())
        .andExpect(header().string("X-Accel-Buffering", "no"))
        .andExpect(content().string("ok"));
    full.perform(
            options("/v1/chat/completions")
                .header("Origin", "http://evil.example")
                .header("Access-Control-Request-Method", "POST"))
        .andExpect(status().isForbidden());
    full.perform(get("/chat")).andExpect(redirectedUrl("http://spock:8083/"));
    full.perform(get("/chat/index.html")).andExpect(redirectedUrl("http://spock:8083/"));
  }

  /** A real registry that shows which origins were allowed. */
  private static final class Cors extends CorsRegistry {
    List<String> originsOfV1() {
      return getCorsConfigurations().get("/v1/**").getAllowedOrigins();
    }
  }

  @Test
  void withoutAPublicUrlOnlySpocksOwnOriginIsAllowed() {
    final Cors cors = new Cors();
    new SpockWebConfig("http://spock:8083/ ", null).addCorsMappings(cors);

    assertThat(cors.originsOfV1()).containsExactly("http://spock:8083");
  }

  @Test
  void originsAreAllowedWithoutTheirClosingSlashes() {
    final Cors cors = new Cors();
    new SpockWebConfig("http://spock:8083", "https://nas:8443//").addCorsMappings(cors);

    assertThat(cors.originsOfV1()).containsExactly("http://spock:8083", "https://nas:8443");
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
