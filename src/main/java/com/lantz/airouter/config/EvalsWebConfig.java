package com.lantz.airouter.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.ViewControllerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * Serves the coding eval suite's report (cluster-build#2, the {@code evals} repo) at {@code
 * /evals/}: static pages that {@code evals/run.py} writes into {@code cluster.evals.report-dir}
 * after each run. The dashboard's header links it. Nothing is cached, so a new run shows at once.
 */
@Configuration
public class EvalsWebConfig implements WebMvcConfigurer {

  private final String reportDir;

  /**
   * Creates the configuration.
   *
   * @param reportDir the folder the report is written to ({@code cluster.evals.report-dir})
   */
  public EvalsWebConfig(@Value("${cluster.evals.report-dir}") final String reportDir) {
    this.reportDir = reportDir.endsWith("/") ? reportDir : reportDir + "/";
  }

  @Override
  public void addResourceHandlers(final ResourceHandlerRegistry registry) {
    registry
        .addResourceHandler("/evals/**")
        .addResourceLocations("file:" + reportDir)
        .setCachePeriod(0);
  }

  @Override
  public void addViewControllers(final ViewControllerRegistry registry) {
    registry.addRedirectViewController("/evals", "/evals/index.html");
    registry.addRedirectViewController("/evals/", "/evals/index.html");
  }
}
