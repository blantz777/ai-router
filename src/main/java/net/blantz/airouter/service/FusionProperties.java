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
package net.blantz.airouter.service;

import java.time.Duration;
import java.util.List;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** {@code cluster.fusion.*}: the {@code fusion} alias, its panel and its limits (Ai-router#56). */
@Data
@ConfigurationProperties("cluster.fusion")
public class FusionProperties {

  /**
   * Whether the {@code fusion} alias answers. Off by default: a panel occupies every machine it
   * names for as long as its slowest member takes.
   */
  private boolean enabled;

  /** The backend roles asked, each on its role's first healthy backend. */
  private List<String> panel = List.of("brainiac", "plan", "review");

  /**
   * An optional cloud member: a chain as in {@code cluster.cloud.verify-chain} ({@code groq},
   * {@code openrouter:<model>}), asked only when the cloud gate lets calls out. Blank: none.
   */
  private String cloudMember = "";

  /** How long the panel is waited for; a member that has not answered by then is left out. */
  private Duration memberTimeout = Duration.ofMinutes(3);

  /** The token cap of one member's answer. */
  private int maxTokens = 1500;

  /** The panel's place in each node's line: {@code background}, {@code interactive}. */
  private String priority = "background";
}
