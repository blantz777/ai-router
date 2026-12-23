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
package net.blantz.airouter.tools;

import java.io.PrintStream;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import net.blantz.mcp.api.ToolDefinition;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ApplicationContext;
import org.springframework.stereotype.Component;

/**
 * Prints all registered MCP tools grouped by source and exits.
 *
 * <p>Activated by passing {@code --list-tools=true} on the command line. Each tool is printed with
 * its name, usage mode, and description. After the list is complete the application exits cleanly.
 */
@Component
@ConditionalOnProperty(name = "list-tools", havingValue = "true")
public class ListToolsRunner implements CommandLineRunner {

  private final ClusterMcpTools clusterMcpTools;
  private final ApplicationContext applicationContext;
  final PrintStream out;

  /**
   * Creates a runner that prints to {@code System.out}.
   *
   * @param clusterMcpTools the MCP tool provider
   * @param applicationContext the Spring application context (used for clean exit)
   */
  @Autowired
  public ListToolsRunner(
      final ClusterMcpTools clusterMcpTools, final ApplicationContext applicationContext) {
    this(clusterMcpTools, applicationContext, System.out);
  }

  /**
   * Test constructor — allows injecting a custom {@link PrintStream} instead of {@code System.out}.
   *
   * @param clusterMcpTools the MCP tool provider
   * @param applicationContext the Spring application context (used for clean exit)
   * @param out the output stream to print the tool list to
   */
  ListToolsRunner(
      final ClusterMcpTools clusterMcpTools,
      final ApplicationContext applicationContext,
      final PrintStream out) {
    this.clusterMcpTools = clusterMcpTools;
    this.applicationContext = applicationContext;
    this.out = out;
  }

  @Override
  public void run(final String[] args) {
    final List<ToolDefinition> tools = clusterMcpTools.toolDefinitions();
    final Map<String, List<ToolDefinition>> bySource =
        tools.stream().collect(Collectors.groupingBy(ToolDefinition::source));

    bySource.entrySet().stream()
        .sorted(Map.Entry.comparingByKey())
        .forEach(
            entry -> {
              out.println("Source: " + entry.getKey());
              entry
                  .getValue()
                  .forEach(
                      tool -> {
                        final String usage =
                            (tool instanceof ClusterToolDefinition ctd)
                                ? ctd.usage().name()
                                : "MCP";
                        out.printf(
                            "    %-30s [%-4s]%n  %s%n%n", tool.name(), usage, tool.description());
                      });
              out.println();
            });

    exit();
  }

  /** Exits the application. Override in tests to suppress the real exit. */
  @SuppressWarnings("PMD.DoNotTerminateVM")
  protected void exit() {
    System.exit(SpringApplication.exit(applicationContext, () -> 0));
  }
}
