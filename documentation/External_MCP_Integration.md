# External MCP Integration in ai-router

This document explains how the router integrates external MCP (Model Context Protocol)
servers as subprocesses, how tools are auto-discovered from those servers, and how to
add new ones.

---

## Architecture

### Two-layer tool system

```
                 ┌──────────────────────────────────────────────┐
                 │                  McpTools                    │
                 │          implements McpToolProvider          │
                 │                                              │
                 │  ┌──────────────────────────────────────┐   │
                 │  │  Internal tools (ClusterTools)       │   │
                 │  │  • generate_image                    │   │
                 │  │  • deep_code_review                  │   │
                 │  │  • review_directory                  │   │
                 │  │  • generate_with_plan                │   │
                 │  └──────────────────────────────────────┘   │
                 │                                              │
                 │  ┌──────────────────────────────────────┐   │
                 │  │  External tools (ExternalMcpRegistry)│   │
                 │  │  Auto-discovered from /mcp/*.jar     │   │
                 │  │  • get_weather_forecast (mcpsample)  │   │
                 │  │  • ... any JAR you drop in           │   │
                 │  └──────────────────────────────────────┘   │
                 └──────────────────────────────────────────────┘
```

**`ClusterMcpTools`** (formerly `McpTools`) implements `McpToolProvider` and combines both
layers into the single `List<ToolDefinition>` that `McpController` serves to MCP clients.
```

**Internal tools** are implemented in `ClusterTools` and call the cluster's own Ollama models,
generate images, and walk directories.

**External tools** run as separate subprocesses (or future HTTP services). The router
launches them, discovers their tools automatically, and delegates calls to them.

---

## Key classes

| Class | Role |
|---|---|
| `McpClientSupport` | Framework class — connects to one MCP server (stdio or HTTP), fetches its tool list, executes calls |
| `ExternalMcpRegistry` | Spring `@Component` — scans `classpath:/mcp/*.jar` at startup, creates one `McpClientSupport` per JAR, aggregates tools |
| `ClusterMcpTools` | Spring `@Component` — combines internal `ToolDefinition` list with `ExternalMcpRegistry.allToolDefinitions()` |

---

## How tool auto-discovery works

### Startup sequence

```
Spring startup
  │
  ├── ExternalMcpRegistry() constructor
  │     1. PathMatchingResourcePatternResolver scans classpath:/mcp/*.jar
  │     2. For each JAR found:
  │          a. McpClientSupport.extractJar() copies it to a temp file
  │          b. McpClientSupport.forStdio() launches: java -jar <temp-file>
  │          c. StdioMcpTransport sends MCP initialize handshake over stdin
  │          d. DefaultMcpClient.listTools() returns List<ToolSpecification>
  │          e. Each ToolSpecification → ToolDefinition via buildToolDefinitions()
  │          f. ToolDefinitions added to the registry's aggregated list
  │     3. Logs total tools registered
  │
  ├── ClusterMcpTools(ClusterTools, ExternalMcpRegistry) constructor
  │     • Internal ToolDefinition list built from ClusterTools
  │     • externalMcpRegistry.allToolDefinitions() appended
  │     • Combined list stored as immutable List<ToolDefinition>
  │
  └── Router ready — all tools visible in McpToolProvider.getToolInfo()
```

### ToolDefinition construction from ToolSpecification

`DefaultMcpClient.listTools()` returns LangChain4j `ToolSpecification` objects.
`McpClientSupport.buildToolDefinitions()` converts each one:

| ToolSpecification field | ToolDefinition field |
|---|---|
| `name()` | `name()` |
| `description()` | `description()` |
| `toolParameters().properties()` entries | `parameters()` — name from map key, description from `"description"` value |
| _(derived from name)_ | `hasTool` predicate |

**Predicate derivation**: The tool name is split on `_`, common words (`get`, `set`, `list`,
`fetch`, `a`, `the`, etc.) are filtered out, and the remaining words become the prompt
keywords. For example:

```
get_weather_forecast  →  keywords: ["weather", "forecast"]
                      →  predicate: prompt.contains("weather") || prompt.contains("forecast")

convert_currency      →  keywords: ["convert", "currency"]
                      →  predicate: prompt.contains("convert") || prompt.contains("currency")
```

If no keywords remain after filtering, the predicate returns `false` (tool is only callable
via explicit MCP, not via the router's chat-path keyword detection).

---

## Adding a new external MCP server

### Step 1 — Build a stdio MCP server JAR

The server must:
- Read JSON-RPC 2.0 messages from stdin (newline-delimited)
- Write JSON-RPC 2.0 responses to stdout
- Implement `initialize`, `tools/list`, and `tools/call`

Use `com.lantz:mcpserver` to build one quickly — see `../mcpsample` for a complete
Spring Boot example. Any other MCP-compatible process works too.

### Step 2 — Drop the JAR into resources

```
src/main/resources/mcp/my-service-1.0.0.jar
```

Rebuild the router. The JAR will be embedded in the fat-JAR and automatically extracted
at runtime.

### Step 3 — That's it

Restart the router. `ExternalMcpRegistry` will find the new JAR, launch it, and add its
tools to `McpTools`. No code changes needed.

Verify in the startup logs:
```
ExternalMcpRegistry: found 2 MCP JAR(s) to connect
McpClientSupport[my-service]: connected via stdio, tools=[my_tool_one, my_tool_two]
ExternalMcpRegistry: [my-service] registered 2 tool(s): [my_tool_one, my_tool_two]
ExternalMcpRegistry: 3 external tool(s) registered across 2 server(s)
ClusterMcpTools: 4 internal tool(s), 3 external tool(s) from ExternalMcpRegistry
```

### Optional: tune the timeout

If your tool takes longer than the default 90 seconds to respond, set in
`application.properties`:

```properties
# Per-tool-call timeout for all external stdio MCP clients
mcp.external.tool-timeout-seconds=120
```

---

## Graceful degradation

If a JAR fails to start (Java not found, JAR corrupt, process exits immediately),
`McpClientSupport.isAvailable()` returns `false`, the client's tools are omitted from
the registry, and the router continues operating without them. No startup failure.

Startup log when a server is unavailable:
```
McpClientSupport[my-service]: stdio connection failed — Process exited with code 1
ExternalMcpRegistry: [my-service] unavailable — tools not registered
```

---

## HTTP transport (future)

`McpClientSupport.forHttp(name, baseUrl, timeout)` is a stub that currently returns an
unavailable instance. To activate it when you have an HTTP-based MCP server:

1. Uncomment and complete the `forHttp` body in `McpClientSupport.java` using
   `HttpMcpTransport` from `langchain4j-mcp`:

```java
public static McpClientSupport forHttp(String name, String baseUrl, Duration timeout) {
    McpTransport transport = new HttpMcpTransport.Builder()
            .sseUrl(baseUrl + "/mcp/sse")
            .postUrl(baseUrl + "/mcp")
            .build();
    McpClient client = new DefaultMcpClient.Builder()
            .transport(transport)
            .clientName("ai-router")
            .toolExecutionTimeout(timeout)
            .build();
    var tools = client.listTools();
    // ...rest same as forStdio
}
```

2. Inject the target URL as a `@Value` and add a call to `forHttp` in
   `ExternalMcpRegistry` after the stdio loop:

```java
@Value("${mcp.external.my-service.url:}")
private String myServiceUrl;

// in discoverStdioClients() or a new discoverHttpClients() method:
if (!myServiceUrl.isBlank()) {
    McpClientSupport client = McpClientSupport.forHttp(
            "my-service", myServiceUrl, Duration.ofSeconds(30));
    clients.add(client);
    allTools.addAll(client.buildToolDefinitions());
}
```

The `buildToolDefinitions()`, `executeAsContent()`, and `ToolDefinition` wiring work
identically for HTTP and stdio — only the transport changes.

---

## Source layout

```
src/main/resources/mcp/
└── mcpsample-1.0.0.jar              ← bundled weather service subprocess

src/main/java/com/lantz/airouter/mcp/
├── McpClientSupport.java             ← framework: connects, discovers, executes
└── ExternalMcpRegistry.java          ← Spring bean: scans JARs, aggregates tools

src/main/java/com/lantz/airouter/tools/
└── ClusterMcpTools.java              ← combines internal + external ToolDefinitions
```

---

## Troubleshooting

| Symptom | Cause | Fix |
|---|---|---|
| No external tools registered | No JARs in `/mcp/` or all failed | Check startup log; verify JAR is in `src/main/resources/mcp/` |
| `McpClientSupport[x]: unavailable` | Subprocess failed to start | Check if `java` is on PATH; check JAR is valid |
| Tool times out | Subprocess too slow | Increase `mcp.external.tool-timeout-seconds` |
| Tool not triggered by prompt | Predicate keywords don't match | Tool name keywords are derived from the name; check `McpClientSupport.predicateFromName()` |
| `Resource not found: /mcp/x.jar` | JAR not in resources | Ensure file is in `src/main/resources/mcp/` and rebuild |
