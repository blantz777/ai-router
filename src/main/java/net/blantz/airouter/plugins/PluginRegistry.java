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
package net.blantz.airouter.plugins;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import net.blantz.mcp.api.ToolDefinition;
import net.blantz.mcpclient.McpClientSupport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Spring-managed registry that connects the statically configured {@code plugins.entries[*]} tool
 * servers (see {@link PluginProperties}) and aggregates their tools.
 *
 * <p>Unlike {@link net.blantz.mcpclient.ExternalMcpRegistry}, this registry does not auto-discover
 * anything from the classpath — each entry explicitly supplies both its own {@code name} and its
 * own {@code mcp-url}/{@code stdio-jar}, since the name must stay stable for pairing with the
 * plugin's optional skill (see {@link net.blantz.airouter.config.SkillsConfig}).
 *
 * <p>An entry with {@code enabled=false} is never connected — no process is spawned, no HTTP client
 * is opened.
 */
@Component
public class PluginRegistry {

  /** Creates the registry; Spring populates {@code @Value}/{@code @Autowired} fields first. */
  public PluginRegistry() {}

  private static final Logger log = LoggerFactory.getLogger(PluginRegistry.class);

  /** Default per-tool-call timeout; can be overridden in application properties. */
  @Value("${plugins.tool-timeout-seconds:90}")
  private int toolTimeoutSeconds;

  /** Version reported to plugin MCP servers when this client acts as an MCP client. */
  @Value("${mcp.server.version:1.0.0}")
  private String clientVersion;

  /**
   * The plugin entries to connect on startup, bound from {@code plugins.entries[*]}. Empty by
   * default. Injected by Spring; defaults to an empty instance for non-Spring (unit-test) use.
   */
  @SuppressWarnings("PMD.ImmutableField")
  @Autowired(required = false)
  private PluginProperties pluginProperties = new PluginProperties();

  private final List<McpClientSupport> clients = new ArrayList<>();

  // Package-private setters for the @Value settings, so tests set them without reflection
  // (Ai-router#25).

  void setToolTimeoutSeconds(final int toolTimeoutSeconds) {
    this.toolTimeoutSeconds = toolTimeoutSeconds;
  }

  void setClientVersion(final String clientVersion) {
    this.clientVersion = clientVersion;
  }

  void setPluginProperties(final PluginProperties pluginProperties) {
    this.pluginProperties = pluginProperties;
  }

  private final List<ToolDefinition> allTools = new ArrayList<>();

  /**
   * Connects each enabled plugin's tool server(s) and aggregates the resulting tool definitions.
   *
   * <p>Runs after Spring has injected all {@code @Value}/{@code @Autowired} fields.
   */
  @PostConstruct
  public void init() {
    for (final PluginProperties.Entry entry : pluginProperties.getEntries()) {
      if (!entry.isEnabled()) {
        log.info("PluginRegistry: [{}] tools disabled — skipping", entry.getName());
        continue;
      }
      final int timeoutSeconds =
          entry.getTimeoutSeconds() != null ? entry.getTimeoutSeconds() : toolTimeoutSeconds;
      if (!entry.getStdioJar().isBlank()) {
        connectStdio(entry.getName(), entry.getStdioJar(), Duration.ofSeconds(timeoutSeconds));
      }
      if (!entry.getMcpUrl().isBlank()) {
        connectHttp(
            entry.getName(),
            entry.getMcpUrl(),
            Duration.ofSeconds(timeoutSeconds),
            entry.getHeaders());
      }
    }
  }

  /**
   * Returns all tool definitions from all available plugin clients. The list is built once at
   * startup and is immutable thereafter.
   *
   * @return combined list of {@link ToolDefinition} from all connected plugins
   */
  public List<ToolDefinition> allToolDefinitions() {
    return List.copyOf(allTools);
  }

  /**
   * Returns an unmodifiable snapshot of all registered plugin MCP clients.
   *
   * <p>Intended for health-check callers that need to probe each plugin individually. Each client
   * exposes {@link McpClientSupport#liveStatus()} for a synchronous round-trip check.
   *
   * @return snapshot of all clients; may be empty if no plugins are enabled
   */
  public List<McpClientSupport> clients() {
    return List.copyOf(clients);
  }

  /** Closes all plugin MCP clients and terminates their subprocesses on Spring shutdown. */
  @PreDestroy
  public void closeAll() {
    for (final McpClientSupport client : clients) {
      client.close();
    }
    log.info("PluginRegistry: all {} client(s) closed", clients.size());
  }

  // ── Private ───────────────────────────────────────────────────────────────

  /**
   * Creates a stdio {@link McpClientSupport} for the given plugin.
   *
   * <p>Extracted as a protected method so subclasses (or tests) can override client creation
   * without launching a real subprocess.
   *
   * @param name display name for the plugin
   * @param command subprocess command list
   * @param timeout per-tool-call timeout
   * @param clientVersion MCP handshake version string
   * @return a new {@link McpClientSupport} instance
   */
  protected McpClientSupport createStdioClient(
      final String name,
      final List<String> command,
      final Duration timeout,
      final String clientVersion) {
    return McpClientSupport.forStdio(name, command, timeout, clientVersion);
  }

  /**
   * Creates an HTTP {@link McpClientSupport} for the given plugin.
   *
   * <p>Extracted as a protected method so subclasses (or tests) can override client creation
   * without making a real HTTP connection.
   *
   * @param name display name for the plugin
   * @param baseUrl base URL of the HTTP MCP server
   * @param timeout per-tool-call timeout
   * @param headers extra HTTP headers ({@code "Name: Value"} form) sent on every request, for
   *     servers requiring authentication; may be {@code null} or empty
   * @return a new {@link McpClientSupport} instance
   */
  protected McpClientSupport createHttpClient(
      final String name, final String baseUrl, final Duration timeout, final List<String> headers) {
    return McpClientSupport.forHttp(name, baseUrl, timeout, headers);
  }

  /**
   * Extracts the plugin's bundled jar from the classpath and launches it as a stdio subprocess.
   *
   * @param name display name for the plugin
   * @param stdioJarClasspath classpath-relative jar path, e.g. {@code "plugins/weather-plugin.jar"}
   * @param timeout per-tool-call execution timeout
   */
  private void connectStdio(
      final String name, final String stdioJarClasspath, final Duration timeout) {
    try {
      final Path jarPath = McpClientSupport.extractJar("/" + stdioJarClasspath);
      final McpClientSupport client =
          createStdioClient(
              name, List.of("java", "-jar", jarPath.toString()), timeout, clientVersion);
      registerClient(name, client);
    } catch (Exception e) {
      log.warn("PluginRegistry: [{}] stdio launch failed — {}", name, e.getMessage());
    }
  }

  /**
   * Connects to the plugin's configured HTTP MCP server.
   *
   * @param name display name for the plugin
   * @param url base URL of the HTTP MCP server
   * @param timeout per-tool-call timeout
   * @param headers extra HTTP headers ({@code "Name: Value"} form) sent on every request
   */
  private void connectHttp(
      final String name, final String url, final Duration timeout, final List<String> headers) {
    final McpClientSupport client = createHttpClient(name, url, timeout, headers);
    registerClient(name, client);
  }

  /**
   * Registers a connected client and, if available, aggregates its tool definitions.
   *
   * @param name display name for log messages
   * @param client the connected (or unavailable) client
   */
  private void registerClient(final String name, final McpClientSupport client) {
    clients.add(client);
    if (client.isAvailable()) {
      final List<ToolDefinition> tools = client.buildToolDefinitions();
      allTools.addAll(tools);
      log.info(
          "PluginRegistry: [{}] registered {} tool(s): {}",
          name,
          tools.size(),
          tools.stream().map(ToolDefinition::name).toList());
    } else {
      log.warn("PluginRegistry: [{}] unavailable — tools not registered", name);
    }
  }
}
