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

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/** The job scheduler's settings, {@code cluster.jobs.*} (cluster-build#9). */
@Configuration
@ConfigurationProperties(prefix = "cluster.jobs")
@Getter
@Setter
public class JobsProperties {

  /** Creates the settings; Spring fills them from {@code cluster.jobs.*}. */
  public JobsProperties() {}

  /** Whether jobs run on their schedules at all ({@code run now} still works). */
  private boolean enabled = true;

  /** The jobs file; the bundled one is copied here when it is missing. */
  private String file = System.getProperty("user.home") + "/ai-env/router/jobs.yaml";

  /** Where each job's run history ({@code <name>.jsonl}) and the scheduler's state are kept. */
  private String dir = System.getProperty("user.home") + "/ai-env/router/jobs";

  /** The time zone of a job's schedule when it names none; blank for the system's. */
  private String zone = "";

  /** Runs kept per job. */
  private int keep = 50;

  /** Forgejo, for jobs tied to an issue. */
  private String forgejoUrl = "http://synology.blantz.net:3000";

  /** The token Forgejo calls use (read on each call, never logged). */
  private String forgejoTokenFile =
      System.getProperty("user.home") + "/ai-env/git-agent/forgejo-token";

  /** The label a job adds to its issue when its result is the job's {@code attention} value. */
  private String attentionLabel = "needs-you";
}
