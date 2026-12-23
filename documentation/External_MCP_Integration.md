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
                 │  │  Internal tools (net.blantz.airouter. │   │
                 │  │  tools.* classes)                    │   │
                 │  │  • generate_image                    │   │
                 │  │  • deep_code_review                  │   │
                 │  │  • review_file                       │   │
                 │  │  • review_directory                  │   │
                 │  │  • generate_with_plan                │   │
                 │  │  • web_search                        │   │
                 │  │  • activate_skill (when skills exist)│   │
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

**`ClusterMcpTools`** (`net.blantz.airouter.utils`, formerly `McpTools`) implements
`McpToolProvider` and combines both layers into the single `List<ToolDefinition>` that
`McpController` serves to MCP clients.

**Internal tools** are implemented as individual classes under `net.blantz.airouter.tools`
(`GenerateImageTool`, `DeepCodeReviewTool`, `ReviewFileTool`, `ReviewDirectoryTool`,
`GenerateWithPlanTool`, `WebSearchTool`); `ClusterMcpTools` wires them together and registers each
as a `ToolDefinition`. They call the cluster's own Ollama models, generate images, walk
directories, and search the web (via SearXNG). An `activate_skill` tool is also registered when
any Agent Skills are bundled under `src/main/resources/skills/` (see `Skills_Activation_Design.md`).

**External tools** run as separate subprocesses (stdio) or HTTP services. They are discovered by
`ExternalMcpRegistry` (in the `net.blantz:mcpclient` library, exposed to the router via the
`LocalConfig` seam — `ClusterConfig` autowires the registry) and appended to the internal list.
The router launches/connects them, discovers their tools automatically, and delegates calls to them.

---

## Key classes

The MCP **client** layer (`McpClientSupport`, `ExternalMcpRegistry`) was extracted into the
reusable **`net.blantz:mcpclient`** library (`../mcpclient`, package `net.blantz.mcpclient`); it is
a direct dependency of Ai-router (`net.blantz:mcpclient:2.0.1-SNAPSHOT`). Ai-router consumes it through the `LocalConfig`
seam: `ClusterConfig` autowires `ExternalMcpRegistry` and exposes its tools via
`allToolDefinitions()` / `buildPromptMessage()`.

| Class | Module | Role |
|---|---|---|
| `McpClientSupport` | `net.blantz:mcpclient` | Connects to one MCP server (stdio or HTTP), fetches its tool list, executes calls |
| `ExternalMcpRegistry` | `net.blantz:mcpclient` | Spring `@Component` (auto-configured) — scans `classpath:/mcp/*.jar` at `@PostConstruct`, launches each as a stdio subprocess, then connects each enabled `mcp.http.servers[*]` entry, aggregates tools |
| `ClusterConfig` | Ai-router | Implements `LocalConfig`; autowires `ExternalMcpRegistry` and surfaces its tools to the protocol layer |
| `ClusterMcpTools` | Ai-router (`net.blantz.airouter.utils`) | Spring `@Component` — combines internal `ToolDefinition` list with `localConfig.allToolDefinitions()` |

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
  ├── ClusterMcpTools(tool beans…, SkillRegistry, LocalConfig) constructor
  │     • Internal ToolDefinition list built from the net.blantz.airouter.tools.* beans
  │     • activate_skill tool added if any skills are bundled
  │     • localConfig.allToolDefinitions() (external tools) appended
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

Use `net.blantz:mcpserver` to build one quickly — see `../mcpsample` for a complete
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
McpTools: 6 internal tool(s), 3 external tool(s) from LocalConfig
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

## HTTP transport

HTTP transport is now fully implemented in `net.blantz:mcpclient` —
`McpClientSupport.forHttp(name, baseUrl, timeout, headers)` builds a `StreamableHttpMcpClient`
(Streamable HTTP / JSON-RPC over `POST /mcp`, negotiating `application/json, text/event-stream`
and capturing the `Mcp-Session-Id`). No code changes are needed to add an HTTP MCP server — it is
configured declaratively in `mcp.properties`:

```properties
mcp.http.servers[0].name=github
mcp.http.servers[0].url=https://api.githubcopilot.com
mcp.http.servers[0].headers[0]=Authorization: Bearer ghp_xxx

mcp.http.servers[1].name=mcpsample
mcp.http.servers[1].url=http://localhost:8090
mcp.http.servers[1].timeout-seconds=120
mcp.http.servers[1].headers[0]=X-API-Key: my-secret-key
```

`ExternalMcpRegistry.init()` connects each enabled `mcp.http.servers[*]` entry after the stdio
JAR loop. `buildToolDefinitions()`, `executeAsContent()`, and `ToolDefinition` wiring work
identically for HTTP and stdio — only the transport changes. See the `net.blantz:mcpclient`
docs for the full property table.

---

## Source layout

```
Ai-router/src/main/resources/mcp/
└── mcpsample-1.0.0.jar              ← bundled weather service subprocess

Ai-router/src/main/java/net/blantz/airouter/
├── utils/ClusterMcpTools.java       ← combines internal + external ToolDefinitions
├── tools/*.java                     ← internal tool implementations
└── config/ClusterConfig.java        ← LocalConfig seam; surfaces ExternalMcpRegistry tools

../mcpclient/src/main/java/net/blantz/mcpclient/   ← MCP CLIENT library (extracted)
├── McpClientSupport.java             ← connects, discovers, executes (stdio + HTTP)
├── ExternalMcpRegistry.java          ← scans JARs + HTTP servers, aggregates tools
├── StreamableHttpMcpClient.java      ← Streamable HTTP transport / handshake
└── McpHttpProperties.java            ← @ConfigurationProperties("mcp.http")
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
