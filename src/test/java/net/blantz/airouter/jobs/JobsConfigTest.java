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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.langchain4j.model.chat.ChatModel;
import java.lang.reflect.Field;
import net.blantz.airouter.tools.ClusterMcpTools;
import net.blantz.airouter.tools.FetchPageTool;
import net.blantz.airouter.tools.WebSearchTool;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

@DisplayName("JobsConfig")
class JobsConfigTest {

  @Test
  @DisplayName("the scheduler runs on its own two daemon threads, ready to use")
  void scheduler() throws Exception {
    final JobScheduler s =
        new JobsConfig()
            .jobScheduler(
                new JobsProperties(),
                mock(Environment.class),
                mock(BriefingJob.class),
                mock(ChatModel.class),
                mock(ChatModel.class),
                mock(ClusterMcpTools.class),
                mock(FetchPageTool.class),
                mock(WebSearchTool.class));
    final Field f = JobScheduler.class.getDeclaredField("scheduler");
    f.setAccessible(true);
    final ThreadPoolTaskScheduler threads = (ThreadPoolTaskScheduler) f.get(s);
    try {
      assertEquals(2, threads.getScheduledThreadPoolExecutor().getCorePoolSize());
      assertEquals("job-", threads.getThreadNamePrefix());
      assertTrue(threads.isDaemon());
    } finally {
      threads.shutdown();
    }
  }

  @Test
  @DisplayName("the ready event starts the scheduler")
  void start() {
    final JobScheduler s = mock(JobScheduler.class);
    final ConfigurableApplicationContext ctx = mock(ConfigurableApplicationContext.class);
    when(ctx.getBean(JobScheduler.class)).thenReturn(s);
    final ApplicationReadyEvent event = mock(ApplicationReadyEvent.class);
    when(event.getApplicationContext()).thenReturn(ctx);
    new JobsConfig().start(event);
    verify(s).start();
  }
}
