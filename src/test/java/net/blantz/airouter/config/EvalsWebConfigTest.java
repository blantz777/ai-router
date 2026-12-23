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

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.Resource;
import org.springframework.mock.web.MockServletContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.context.support.StaticWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistration;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.handler.SimpleUrlHandlerMapping;
import org.springframework.web.servlet.resource.ResourceHttpRequestHandler;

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

  /** A real registry that shows where its handlers read their files from. */
  private static final class Handlers extends ResourceHandlerRegistry {
    Handlers() {
      super(new StaticWebApplicationContext(), new MockServletContext());
    }

    List<String> locations() throws Exception {
      final ResourceHttpRequestHandler handler =
          (ResourceHttpRequestHandler)
              ((SimpleUrlHandlerMapping) getHandlerMapping()).getUrlMap().get("/evals/**");
      final List<String> urls = new ArrayList<>();
      for (final Resource location : handler.getLocations()) {
        urls.add(location.getURL().toString());
      }
      return urls;
    }
  }

  // A location without its closing slash would be read as a file, one with two as another folder.
  @ParameterizedTest
  @ValueSource(strings = {"/tmp/report", "/tmp/report/"})
  void theFolderIsServedWithExactlyOneClosingSlash(final String folder) throws Exception {
    final Handlers handlers = new Handlers();
    new EvalsWebConfig(folder).addResourceHandlers(handlers);

    assertThat(handlers.locations()).containsExactly("file:/tmp/report/");
  }

  // The registry may tidy a location up; what the config hands it is what must end in one slash.
  @ParameterizedTest
  @ValueSource(strings = {"/tmp/report", "/tmp/report/"})
  void theFolderIsHandedOverWithExactlyOneClosingSlash(final String folder) {
    final ResourceHandlerRegistry registry = mock(ResourceHandlerRegistry.class);
    final ResourceHandlerRegistration registration = mock(ResourceHandlerRegistration.class);
    when(registry.addResourceHandler(any(String[].class))).thenReturn(registration);
    when(registration.addResourceLocations(any(String[].class))).thenReturn(registration);

    new EvalsWebConfig(folder).addResourceHandlers(registry);

    verify(registration).addResourceLocations("file:/tmp/report/");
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
