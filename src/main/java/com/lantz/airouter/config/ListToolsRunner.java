package com.lantz.airouter.config;

import com.lantz.airouter.tools.ClusterToolDefinition;
import com.lantz.airouter.tools.RouterTool;
import com.lantz.airouter.utils.ClusterMcpTools;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ApplicationContext;
import org.springframework.stereotype.Component;

/**
 * Prints all registered MCP tools grouped by source and exits.
 *
 * <p>Activated by passing {@code --list-tools} on the command line. Each tool is printed with its
 * name, usage mode, and description. After the list is complete the application exits cleanly. When
 * {@code --list-tools} is absent the runner returns immediately without side effects.
 */
@Component
@ConditionalOnProperty(name = "list-tools", havingValue = "true")
public class ListToolsRunner implements CommandLineRunner {

  private final ClusterMcpTools clusterMcpTools;
  private final ApplicationContext applicationContext;
  final PrintStream out;

  @Autowired
  public ListToolsRunner(
      final ClusterMcpTools clusterMcpTools, final ApplicationContext applicationContext) {
    this(clusterMcpTools, applicationContext, System.out);
  }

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
    List<ClusterToolDefinition> tools = new ArrayList<>(clusterMcpTools.getTools());
    tools.addAll(RouterTool.toClusterToolDefinitions(clusterMcpTools.llmTools()));
    final Map<String, List<ClusterToolDefinition>> bySource =
        tools.stream().collect(Collectors.groupingBy(ClusterToolDefinition::source));

    bySource.entrySet().stream()
        .sorted(Map.Entry.comparingByKey())
        .forEach(
            entry -> {
              out.println("Source: " + entry.getKey());
              entry
                  .getValue()
                  .forEach(
                      tool ->
                          out.printf(
                              "    %-30s [%-4s]%n  %s%n%n",
                              tool.name(), tool.usage().name(), tool.description()));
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
