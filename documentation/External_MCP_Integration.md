# External MCP Integration in ai-router

This document explains how the ai-router integrates external MCP (Model Context Protocol)
servers as subprocesses, using the bundled weather service as a worked example, and gives
step-by-step instructions for adding any new external MCP server.

---

## How it works

### Two-layer tool architecture

The router exposes tools in two complementary ways:

```
                 ┌─────────────────────────────────────────────┐
                 │               McpTools                      │
                 │  implements McpToolProvider                  │
                 │                                             │
                 │  ┌─────────────────────────────────────┐   │
                 │  │  Internal tools (ClusterTools)      │   │
                 │  │  • generate_image                   │   │
                 │  │  • deep_code_review                 │   │
                 │  │  • review_directory                 │   │
                 │  │  • generate_with_plan               │   │
                 │  └─────────────────────────────────────┘   │
                 │                                             │
                 │  ┌─────────────────────────────────────┐   │
                 │  │  External tools (McpClientSupport)  │   │
                 │  │  • get_weather_forecast             │   │
                 │  │  • ... (your new tools here)        │   │
                 │  └─────────────────────────────────────┘   │
                 └─────────────────────────────────────────────┘
```

- **Internal tools** are implemented directly in Java by `ClusterTools`. They call the
  cluster's Ollama models, walk directories, and generate images.
- **External tools** run as separate processes (stdio MCP servers). The router launches
  them as subprocesses and communicates over stdin/stdout using JSON-RPC 2.0.

---

## How the stdio MCP client works

### Key classes

| Class | Role |
|---|---|
| `McpClientSupport` | Spring `@Component` that manages one external MCP server subprocess |
| `StdioMcpTransport` | LangChain4j transport that reads/writes JSON-RPC over stdin/stdout |
| `DefaultMcpClient` | LangChain4j client — wraps the transport, handles initialize/listTools/executeTool |
| `McpTools` | Combines internal `ToolDefinition` list with external ones from `McpClientSupport` |

### Lifecycle

```
Spring startup
  │
  ├── McpClientSupport() constructor runs
  │     1. Extract bundled JAR from classpath to temp file
  │        (resources inside a fat-JAR cannot be exec'd directly)
  │     2. Build StdioMcpTransport → launch subprocess via java -jar
  │     3. Build DefaultMcpClient → sends MCP initialize handshake
  │     4. Call client.listTools() to verify connection
  │     5. Set available = true  (false if any step fails)
  │
  ├── McpTools() constructor runs
  │     • Builds ToolDefinition list from ClusterTools (always present)
  │     • If mcpClientSupport.isAvailable():
  │         adds get_weather_forecast ToolDefinition with
  │         executor = (args, key) -> mcpClientSupport.executeAsContent(...)
  │
  └── Router ready to serve requests
         │
         └── When prompt matches isWeatherRequest():
               McpTools.findMcpTool() → "get_weather_forecast"
               AnthropicController emits tool_use SSE block
               Claude Code calls POST /mcp tools/call
               McpController.handleToolsCall() → McpTools.dispatchToolCall()
               → McpClientSupport.executeAsContent()
               → client.executeTool(ToolExecutionRequest)
               → StdioMcpTransport writes JSON-RPC to subprocess stdin
               → subprocess executes, writes result to stdout
               → result returned as MCP content block

Spring shutdown (@PreDestroy)
  └── McpClientSupport.close() → client.close() → subprocess terminates
```

### Graceful degradation

If the subprocess fails to start (Java not found, JAR missing, port conflict, etc.),
`McpClientSupport.isAvailable()` returns `false`. The `ToolDefinition` for that service
is simply not added to `McpTools`, so the router continues operating normally without
the external tool. No startup failure, no exception propagation.

---

## The weather example (`mcpsample`)

### Files involved

```
src/main/resources/mcp/
└── mcpsample-1.0.0.jar          ← bundled mcpsample subprocess JAR

src/main/java/com/lantz/airouter/tools/
├── McpClientSupport.java         ← manages the mcpsample subprocess
└── McpTools.java                 ← adds get_weather_forecast ToolDefinition
```

### `McpClientSupport` (weather server)

```java
@Component
public class McpClientSupport {

    public McpClientSupport() {
        Path jarPath = extractJar();   // copies /mcp/mcpsample-1.0.0.jar to temp file

        StdioMcpTransport transport = new StdioMcpTransport.Builder()
                .command(List.of("java", "-jar", jarPath.toString()))
                .logEvents(false)
                .build();

        client = new DefaultMcpClient.Builder()
                .transport(transport)
                .clientName("ai-router")
                .toolExecutionTimeout(Duration.ofSeconds(90))
                .build();

        client.listTools();   // verifies connection; sets available = true
    }

    public ArrayNode executeAsContent(String toolName, JsonNode arguments) {
        // serialises arguments to JSON, calls client.executeTool(),
        // wraps the text result as an MCP content block
    }
}
```

### `ToolDefinition` in `McpTools`

```java
if (mcpClientSupport.isAvailable()) {
    external.add(ToolDefinition.of(
        "get_weather_forecast",
        "Use this tool whenever the user asks about the weather...",
        List.of(new ToolParameter("location", "City name or landmark.")),
        McpTools::isWeatherRequest,         // prompt-detection predicate
        (args, key) -> mcpClientSupport.executeAsContent("get_weather_forecast", args)
    ));
}
```

---

## Adding a new external MCP server — step by step

### Prerequisites

- A working stdio MCP server JAR (see `../mcpsample` for a Spring Boot example, or use any
  MCP-compatible process that reads stdin / writes stdout).
- The server must implement the MCP 2024-11-05 Streamable HTTP stdio protocol (newline-delimited
  JSON-RPC 2.0).

### Step 1 — Bundle the JAR

Copy the server JAR into:
```
src/main/resources/mcp/my-service-1.0.0.jar
```

It will be embedded in the fat-JAR and extracted to a temp file at runtime.

### Step 2 — Create a support bean

Create `src/main/java/com/lantz/airouter/tools/MyServiceClientSupport.java`:

```java
@Component
public class MyServiceClientSupport {

    private static final Logger log = LoggerFactory.getLogger(MyServiceClientSupport.class);
    private static final String JAR_RESOURCE = "/mcp/my-service-1.0.0.jar";

    private final McpClient client;
    private final boolean available;

    public MyServiceClientSupport() {
        McpClient builtClient = null;
        boolean ok = false;
        try {
            Path jarPath = extractJar();

            StdioMcpTransport transport = new StdioMcpTransport.Builder()
                    .command(List.of("java", "-jar", jarPath.toString()))
                    .logEvents(false)
                    .build();

            builtClient = new DefaultMcpClient.Builder()
                    .transport(transport)
                    .clientName("ai-router")
                    .toolExecutionTimeout(Duration.ofSeconds(30))  // tune for your tool
                    .build();

            var tools = builtClient.listTools();
            log.info("MyServiceClientSupport: connected, tools={}", 
                     tools.stream().map(t -> t.name()).toList());
            ok = true;

        } catch (Exception e) {
            log.warn("MyServiceClientSupport: unavailable — {}", e.getMessage());
        }
        this.client = builtClient;
        this.available = ok;
    }

    public boolean isAvailable() { return available; }

    public ArrayNode executeAsContent(String toolName, JsonNode arguments) {
        JsonNodeFactory f = JsonNodeFactory.instance;
        if (!available || client == null) {
            return f.arrayNode().add(f.objectNode()
                    .put("type", "text")
                    .put("text", "Service unavailable."));
        }
        try {
            String result = client.executeTool(
                    ToolExecutionRequest.builder()
                            .id(UUID.randomUUID().toString())
                            .name(toolName)
                            .arguments(new ObjectMapper().writeValueAsString(arguments))
                            .build());
            return f.arrayNode().add(f.objectNode()
                    .put("type", "text")
                    .put("text", result != null ? result : ""));
        } catch (Exception e) {
            log.error("MyServiceClientSupport: tool '{}' failed: {}", toolName, e.getMessage(), e);
            return f.arrayNode().add(f.objectNode()
                    .put("type", "text")
                    .put("text", "Tool failed: " + e.getMessage()));
        }
    }

    @PreDestroy
    public void close() {
        if (client != null) try { client.close(); } catch (Exception ignored) {}
    }

    private Path extractJar() throws IOException {
        try (InputStream in = getClass().getResourceAsStream(JAR_RESOURCE)) {
            if (in == null) throw new IOException("Resource not found: " + JAR_RESOURCE);
            Path dest = Files.createTempFile("my-service-", ".jar");
            dest.toFile().deleteOnExit();
            Files.copy(in, dest, StandardCopyOption.REPLACE_EXISTING);
            return dest;
        }
    }
}
```

### Step 3 — Add the prompt-detection predicate to `McpTools`

In `McpTools.java`, add a static method:

```java
public static boolean isMyServiceRequest(String prompt) {
    if (prompt == null || prompt.isBlank()) return false;
    String lower = prompt.toLowerCase();
    return lower.contains("your keyword") || lower.contains("another keyword");
}
```

### Step 4 — Wire the `ToolDefinition` in `McpTools`

Update the `McpTools` constructor to accept and use the new bean:

```java
public McpTools(ClusterTools clusterTools,
                McpClientSupport mcpClientSupport,
                MyServiceClientSupport myServiceClientSupport) {

    // ... existing internal tools ...

    List<ToolDefinition> external = new ArrayList<>();

    // Existing weather tool
    if (mcpClientSupport.isAvailable()) {
        external.add(ToolDefinition.of("get_weather_forecast", ...));
    }

    // New tool from your service
    if (myServiceClientSupport.isAvailable()) {
        external.add(ToolDefinition.of(
            "my_tool_name",
            "Use this tool when the user asks about X. " +
            "Returns Y. Powered by my-service.",
            List.of(new ToolParameter("param_name", "What the parameter means.")),
            McpTools::isMyServiceRequest,
            (args, key) -> myServiceClientSupport.executeAsContent("my_tool_name", args)
        ));
    }

    List<ToolDefinition> all = new ArrayList<>(internal);
    all.addAll(external);
    this.tools = Collections.unmodifiableList(all);
}
```

That's all. The `ToolDefinition` auto-appears in:
- `GET /mcp tools/list` (MCP clients see it)
- `AnthropicController` keyword routing (Claude Code via chat path)
- `DispatchService.mcpTools.findMcpTool()` (router's tool dispatch)

---

## HTTP transport (alternative)

If the external MCP server is already running as an HTTP service (not a subprocess),
use `HttpMcpTransport` instead of `StdioMcpTransport`:

```java
import dev.langchain4j.mcp.client.transport.http.HttpMcpTransport;

HttpMcpTransport transport = new HttpMcpTransport.Builder()
        .sseUrl("http://my-service:8090/mcp/sse")    // SSE endpoint
        .postUrl("http://my-service:8090/mcp")       // POST endpoint
        .build();

client = new DefaultMcpClient.Builder()
        .transport(transport)
        .clientName("ai-router")
        .build();
```

No JAR extraction needed. The `executeAsContent` and `ToolDefinition` wiring remain identical.

---

## Dependencies

External MCP client support is provided by:
```groovy
// build.gradle — already present
implementation 'dev.langchain4j:langchain4j-mcp'
```

This module is managed by the LangChain4j BOM (`1.0.0-beta1`) so no explicit version needed.

---

## Troubleshooting

| Symptom | Likely cause | Fix |
|---|---|---|
| `McpClientSupport: unavailable` at startup | `java` not on PATH, or JAR not found | Verify `java` is in the environment; check the resource path in `JAR_RESOURCE` |
| Tool not appearing in `tools/list` | `isAvailable()` returned false | See startup log for the actual exception |
| Tool returns "Service unavailable" | subprocess died after startup | Check stderr output from the subprocess; increase `toolExecutionTimeout` |
| Tool times out | subprocess too slow | Increase `toolExecutionTimeout(Duration.ofSeconds(...))` in the builder |
| `Resource not found: /mcp/xxx.jar` | JAR not in `src/main/resources/mcp/` | Copy the JAR and rebuild |
