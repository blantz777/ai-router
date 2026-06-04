package com.lantz.airouter.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.mcp.client.DefaultMcpClient;
import dev.langchain4j.mcp.client.McpClient;
import dev.langchain4j.mcp.client.transport.stdio.StdioMcpTransport;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

/**
 * Manages a stdio-transport MCP client that talks to the bundled
 * {@code mcpsample} subprocess ({@code src/main/resources/mcp/mcpsample-1.0.0.jar}).
 *
 * <h2>Pattern</h2>
 * This class demonstrates how to embed and run an external MCP server as a
 * subprocess and call its tools from the router.  The same pattern applies to
 * any stdio-capable MCP server:
 * <ol>
 *   <li>Bundle the server JAR (or binary) in {@code src/main/resources/mcp/}.</li>
 *   <li>Extract it to a temp file at startup so it is runnable from a fat-JAR context.</li>
 *   <li>Build a {@link StdioMcpTransport} pointing at the extracted file.</li>
 *   <li>Build a {@link DefaultMcpClient} using that transport.</li>
 *   <li>Expose an {@link #executeAsContent} method that the router's
 *       {@link McpTools} {@link com.lantz.mcp.ToolDefinition} executors call.</li>
 * </ol>
 *
 * <h2>Lifecycle</h2>
 * The subprocess is launched when this bean is constructed and killed when the
 * Spring context closes (via {@link #close()}).  If the JAR cannot be extracted
 * or the subprocess fails to start, {@link #isAvailable()} returns {@code false}
 * and all execute calls return an error content block rather than throwing.
 *
 * <h2>Adding a new external MCP server</h2>
 * <ol>
 *   <li>Drop the server JAR into {@code src/main/resources/mcp/}.</li>
 *   <li>Add a new {@code McpClientSupport}-style bean for it.</li>
 *   <li>Add a {@link com.lantz.mcp.ToolDefinition} to {@link McpTools} that
 *       delegates its executor to the new bean's {@code executeAsContent}.</li>
 * </ol>
 */
@Component
public class McpClientSupport {

    private static final Logger log = LoggerFactory.getLogger(McpClientSupport.class);

    /** Classpath resource path of the bundled MCP server JAR. */
    private static final String JAR_RESOURCE = "/mcp/mcpsample-1.0.0.jar";

    private final McpClient client;
    private final boolean available;
    private final ObjectMapper mapper = new ObjectMapper();

    public McpClientSupport() {
        McpClient builtClient = null;
        boolean ok = false;

        try {
            Path jarPath = extractJar();
            log.info("McpClientSupport: extracted mcpsample JAR to {}", jarPath);

            StdioMcpTransport transport = new StdioMcpTransport.Builder()
                    .command(List.of("java", "-jar", jarPath.toString()))
                    .logEvents(false)
                    .build();

            builtClient = new DefaultMcpClient.Builder()
                    .transport(transport)
                    .clientName("ai-router")
                    .clientVersion("1.0.0")
                    .toolExecutionTimeout(Duration.ofSeconds(90))
                    .build();

            // Verify the server responds by listing its tools
            var tools = builtClient.listTools();
            log.info("McpClientSupport: connected to mcpsample, tools available: {}",
                    tools.stream().map(t -> t.name()).toList());
            ok = true;

        } catch (Exception e) {
            log.warn("McpClientSupport: failed to start mcpsample subprocess — " +
                     "weather tool will be unavailable: {}", e.getMessage());
        }

        this.client = builtClient;
        this.available = ok;
    }

    // ── Public API ────────────────────────────────────────────────────────────

    /**
     * Returns {@code true} if the subprocess started successfully and is ready
     * to handle tool calls.
     *
     * @return {@code true} when the MCP client is operational
     */
    public boolean isAvailable() {
        return available;
    }

    /**
     * Calls the named tool on the external MCP server and returns the result
     * as an MCP content-block array suitable for a {@link com.lantz.mcp.ToolDefinition}
     * executor.
     *
     * <p>The {@code arguments} {@link JsonNode} is serialised to a JSON string
     * before being passed to the MCP client.  The text result from the server
     * is wrapped in a single {@code {"type":"text","text":"..."}} block.</p>
     *
     * <p>If the client is unavailable, an error content block is returned
     * instead of throwing so the router can still return a graceful response.</p>
     *
     * @param toolName  the MCP tool name, e.g. {@code "get_weather_forecast"}
     * @param arguments the tool arguments as a {@link JsonNode} object
     * @return MCP content-block array with the tool result or an error message
     */
    public ArrayNode executeAsContent(String toolName, JsonNode arguments) {
        JsonNodeFactory f = JsonNodeFactory.instance;

        if (!available || client == null) {
            return f.arrayNode().add(f.objectNode()
                    .put("type", "text")
                    .put("text", "Weather service is unavailable (mcpsample subprocess not running)."));
        }

        try {
            String argsJson = mapper.writeValueAsString(arguments);
            log.info("McpClientSupport: calling tool='{}' args={}", toolName, argsJson);

            ToolExecutionRequest request = ToolExecutionRequest.builder()
                    .id(UUID.randomUUID().toString())
                    .name(toolName)
                    .arguments(argsJson)
                    .build();

            String result = client.executeTool(request);
            log.info("McpClientSupport: tool='{}' returned {} chars", toolName,
                    result != null ? result.length() : 0);

            return f.arrayNode().add(f.objectNode()
                    .put("type", "text")
                    .put("text", result != null ? result : ""));

        } catch (Exception e) {
            log.error("McpClientSupport: tool '{}' failed: {}", toolName, e.getMessage(), e);
            return f.arrayNode().add(f.objectNode()
                    .put("type", "text")
                    .put("text", "Tool execution failed: " + e.getMessage()));
        }
    }

    // ── Lifecycle ─────────────────────────────────────────────────────────────

    /** Closes the MCP client and terminates the subprocess on Spring context shutdown. */
    @PreDestroy
    public void close() {
        if (client != null) {
            try {
                client.close();
                log.info("McpClientSupport: MCP client closed");
            } catch (Exception e) {
                log.warn("McpClientSupport: error closing MCP client: {}", e.getMessage());
            }
        }
    }

    // ── Private helpers ───────────────────────────────────────────────────────

    /**
     * Extracts the bundled JAR from the classpath to a temp file so it can be
     * executed as a subprocess.  Necessary because resources inside a fat JAR
     * cannot be directly passed to {@code java -jar}.
     *
     * @return the path of the extracted temp file
     * @throws IOException if the resource is missing or cannot be written
     */
    private Path extractJar() throws IOException {
        try (InputStream in = McpClientSupport.class.getResourceAsStream(JAR_RESOURCE)) {
            if (in == null) {
                throw new IOException("Resource not found on classpath: " + JAR_RESOURCE);
            }
            Path dest = Files.createTempFile("mcpsample-", ".jar");
            dest.toFile().deleteOnExit();
            Files.copy(in, dest, StandardCopyOption.REPLACE_EXISTING);
            return dest;
        }
    }
}
