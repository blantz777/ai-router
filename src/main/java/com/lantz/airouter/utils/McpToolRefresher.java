package com.lantz.airouter.utils;

import com.lantz.mcpclient.ExternalMcpRegistry;
import com.lantz.mcpserver.service.McpService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * Keeps the router's tool lists current when an external MCP server that was unreachable at startup
 * connects later (e.g. git-agent after a network outage): rebuilds {@link ClusterMcpTools} and
 * re-registers {@code /mcp}'s tools. Before this, such tools reached the registry but not keyword
 * dispatch or {@code /mcp} until the router restarted.
 */
@Component
public class McpToolRefresher {

  private static final Logger log = LoggerFactory.getLogger(McpToolRefresher.class);

  private final ClusterMcpTools tools;
  private final ObjectProvider<McpService> mcpService;

  /**
   * Subscribes to the registry's tool changes.
   *
   * @param registry the external MCP servers
   * @param tools the router's tool lists
   * @param mcpService the {@code /mcp} endpoint, when it is enabled
   */
  public McpToolRefresher(
      final ExternalMcpRegistry registry,
      final ClusterMcpTools tools,
      final ObjectProvider<McpService> mcpService) {
    this.tools = tools;
    this.mcpService = mcpService;
    registry.addToolsChangedListener(this::refresh);
  }

  /** Rebuilds the tool lists, then {@code /mcp}'s registered tools. */
  void refresh() {
    tools.refresh();
    log.info("McpToolRefresher: tool lists rebuilt — {} tool(s)", tools.getTools().size());
    mcpService.ifAvailable(McpService::refreshTools);
  }
}
