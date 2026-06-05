package com.lantz.airouter.mcp;

import com.lantz.mcp.tools.ToolDefinition;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * Spring-managed registry that auto-discovers external MCP servers and aggregates
 * their tools as {@link ToolDefinition} instances for use by {@link com.lantz.airouter.utils.McpTools}.
 *
 * <h2>Stdio auto-discovery</h2>
 * On startup the registry scans the classpath for {@code /mcp/*.jar} resources.
 * Each JAR found is extracted to a temp file and launched as a subprocess via
 * {@link McpClientSupport#forStdio}.  The server's tool list is fetched via
 * {@code listTools()} and each tool becomes a {@link ToolDefinition} with an
 * auto-derived prompt-detection predicate (see
 * {@link McpClientSupport#predicateFromName}).
 *
 * <h2>HTTP clients (future)</h2>
 * To add an HTTP-based MCP server, inject properties (base URL, timeout, etc.)
 * and call {@link McpClientSupport#forHttp} in the constructor after the stdio
 * loop.  The resulting client is appended to {@code clients} and its tools join
 * the aggregated list automatically — no other changes required.
 *
 * <h2>Graceful degradation</h2>
 * If a JAR fails to start (Java not found, server error, etc.),
 * {@link McpClientSupport#isAvailable()} returns {@code false} and that client's
 * tools are simply omitted from the aggregated list.  The rest of the router
 * continues operating normally.
 */
@Component
public class ExternalMcpRegistry {

    private static final Logger log = LoggerFactory.getLogger(ExternalMcpRegistry.class);

    /** Default per-tool-call timeout; can be overridden in application.properties. */
    @Value("${mcp.external.tool-timeout-seconds:90}")
    private int toolTimeoutSeconds;

    /** Version reported to external MCP servers when this router acts as an MCP client. */
    @Value("${mcp.server.version:1.0.0}")
    private String clientVersion;

    private final List<McpClientSupport> clients = new ArrayList<>();
    private final List<ToolDefinition>   allTools = new ArrayList<>();

    /**
     * Scans the classpath for {@code /mcp/*.jar} resources, launches each as a
     * stdio MCP subprocess, and aggregates the resulting tool definitions.
     *
     * <p>Runs after Spring has injected all {@code @Value} fields so
     * {@link #toolTimeoutSeconds} and {@link #clientVersion} are available.</p>
     */
    @PostConstruct
    public void init() {
        discoverStdioClients(Duration.ofSeconds(toolTimeoutSeconds), clientVersion);
    }

    /**
     * Returns all tool definitions from all available external MCP clients.
     * The list is built once at startup and is immutable thereafter.
     *
     * @return combined list of {@link ToolDefinition} from all connected servers
     */
    public List<ToolDefinition> allToolDefinitions() {
        return List.copyOf(allTools);
    }

    /**
     * Returns an unmodifiable snapshot of all registered MCP clients.
     *
     * <p>Intended for health-check callers (e.g. {@code DashboardStatusController}) that
     * need to probe each server individually.  Each client exposes
     * {@link McpClientSupport#liveStatus()} for a synchronous round-trip check.</p>
     *
     * @return snapshot of all clients; may be empty if no external JARs were found
     */
    public List<McpClientSupport> clients() {
        return List.copyOf(clients);
    }

    /**
     * Builds the prompt message for an external tool discovered by this registry.
     *
     * <p>Returns a tool-specific natural-language string that both triggers the
     * router's keyword-detection predicate and reads well as a narration question.
     * Returns {@code null} for tools with no custom template; callers should fall
     * back to {@link com.lantz.mcp.tools.McpToolProvider#buildPromptMessage} in that case.</p>
     *
     * @param tool the external tool definition
     * @param args the argument values supplied by the user at the slash command
     * @return a prompt message string, or {@code null} to use the generic default
     */
    public String buildPromptMessage(com.lantz.mcp.tools.ToolDefinition tool,
                                      com.fasterxml.jackson.databind.JsonNode args) {
        return switch (tool.name()) {
            case "get_weather_forecast" ->
                    "Weather forecast for " + args.path("location").asText();
            default -> null;
        };
    }

    /** Closes all MCP clients and terminates their subprocesses on Spring shutdown. */
    @PreDestroy
    public void closeAll() {
        for (McpClientSupport client : clients) {
            client.close();
        }
        log.info("ExternalMcpRegistry: all {} client(s) closed", clients.size());
    }

    // ── Private ───────────────────────────────────────────────────────────────

    /**
     * Scans {@code classpath:/mcp/*.jar}, extracts each to a temp file, and
     * creates a {@link McpClientSupport} per JAR via the stdio transport.
     */
    private void discoverStdioClients(Duration timeout, String clientVersion) {
        PathMatchingResourcePatternResolver resolver = new PathMatchingResourcePatternResolver();
        Resource[] resources;
        try {
            resources = resolver.getResources("classpath:/mcp/*.jar");
        } catch (IOException e) {
            log.warn("ExternalMcpRegistry: could not scan /mcp/*.jar — {}", e.getMessage());
            return;
        }

        if (resources.length == 0) {
            log.info("ExternalMcpRegistry: no JARs found under classpath:/mcp/");
            return;
        }

        log.info("ExternalMcpRegistry: found {} MCP JAR(s) to connect", resources.length);

        for (Resource resource : resources) {
            String serverName = jarBaseName(resource);
            try {
                Path jarPath = McpClientSupport.extractJar("/mcp/" + resource.getFilename());

                McpClientSupport client = McpClientSupport.forStdio(
                        serverName,
                        List.of("java", "-jar", jarPath.toString()),
                        timeout,
                        clientVersion);

                clients.add(client);

                if (client.isAvailable()) {
                    List<ToolDefinition> tools = client.buildToolDefinitions();
                    allTools.addAll(tools);
                    log.info("ExternalMcpRegistry: [{}] registered {} tool(s): {}",
                            serverName, tools.size(),
                            tools.stream().map(ToolDefinition::name).toList());
                } else {
                    log.warn("ExternalMcpRegistry: [{}] unavailable — tools not registered",
                            serverName);
                }

            } catch (Exception e) {
                log.warn("ExternalMcpRegistry: failed to initialise [{}] — {}",
                        serverName, e.getMessage());
            }
        }

        log.info("ExternalMcpRegistry: {} external tool(s) registered across {} server(s)",
                allTools.size(), clients.stream().filter(McpClientSupport::isAvailable).count());
    }

    /** Derives a display name from the JAR filename (strips extension and version). */
    private static String jarBaseName(Resource resource) {
        String filename = resource.getFilename();
        if (filename == null) return "unknown";
        // "mcpsample-1.0.0.jar" → "mcpsample"
        String base = filename.replaceAll("\\.jar$", "");
        return base.replaceAll("-\\d+\\.\\d+.*$", "");
    }
}
