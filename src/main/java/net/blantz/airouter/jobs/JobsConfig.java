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
package net.blantz.airouter.jobs;

import dev.langchain4j.model.chat.ChatModel;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import net.blantz.airouter.tools.ClusterMcpTools;
import net.blantz.airouter.tools.FetchPageTool;
import net.blantz.airouter.tools.WebSearchTool;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/**
 * Wires the job scheduler (cluster-build#9). Jobs get their own two-thread scheduler, not a bean,
 * so a long job never delays the router's own {@code @Scheduled} work and Spring Boot's scheduler
 * stays as it is.
 */
@Configuration
public class JobsConfig {

  /** Creates the configuration. */
  public JobsConfig() {}

  /**
   * The scheduler.
   *
   * @param props its settings
   * @param env resolves {@code ${...}} in {@code jobs.yaml}
   * @param briefing the briefing job
   * @param jobStrongModel the brainiac model at background priority
   * @param jobFastModel the fast model at background priority
   * @param tools the router's tools
   * @param fetchPage {@code fetch_page}
   * @param webSearch {@code web_search}
   * @return the scheduler, started when the application is ready
   */
  @Bean(destroyMethod = "stop")
  public JobScheduler jobScheduler(
      final JobsProperties props,
      final Environment env,
      final BriefingJob briefing,
      @Qualifier("jobStrongModel") final ChatModel jobStrongModel,
      @Qualifier("jobFastModel") final ChatModel jobFastModel,
      final ClusterMcpTools tools,
      final FetchPageTool fetchPage,
      final WebSearchTool webSearch) {
    final ThreadPoolTaskScheduler threads = new ThreadPoolTaskScheduler();
    threads.setPoolSize(2);
    threads.setThreadNamePrefix("job-");
    threads.setDaemon(true);
    threads.initialize();
    final PromptJobRunner prompts =
        new PromptJobRunner(
            Map.of("brainiac", jobStrongModel, "fast", jobFastModel),
            tools::llmTools,
            tools::getTools,
            fetchPage,
            webSearch,
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build(),
            PromptJobRunner.langchain4j(props.getMaxToolRounds()),
            props.getRunTimeout());
    return new JobScheduler(
        props,
        env::resolvePlaceholders,
        threads,
        briefing,
        prompts,
        new IssueClient(props.getForgejoUrl(), Path.of(props.getForgejoTokenFile())));
  }

  /**
   * Starts the jobs once the router is up.
   *
   * @param event the ready event
   */
  @EventListener(ApplicationReadyEvent.class)
  public void start(final ApplicationReadyEvent event) {
    event.getApplicationContext().getBean(JobScheduler.class).start();
  }
}
