# Private AI Cluster — LangChain4j Router

Spring Boot 3.5.3 application that acts as the single entry point for all AI clients on the LAN.
Accepts OpenAI, Anthropic, and Ollama wire formats; routes to the correct LangChain4j agent
on the correct cluster node; exposes MCP tools via the `com.lantz:mcpserver` library.

## Build & run

```bash
./gradlew bootJar      # produces build/libs/ai-router-0.0.1-SNAPSHOT.jar
./run.sh               # launch with the required JVM flags (see below)
./run.sh -d            # enable remote debugging on port 5005 (suspends until debugger attaches)
./run.sh -d 5006       # remote debugging on a custom port
```

**Always use `run.sh` instead of a bare `java -jar`.** Two embedded native libraries
require JVM flags that cannot be embedded in the JAR manifest:

| Flag | Library | Reason |
|---|---|---|
| `--enable-native-access=ALL-UNNAMED` | ONNX Runtime 1.20.0 | Loads a bundled `.dylib`/`.so` via `System::load` |
| `-Dio.grpc.netty.shaded.io.netty.noUnsafe=true` | gRPC Netty shaded 1.73.0 | Prevents shaded Netty from acquiring `sun.misc.Unsafe`. The property is **not** `io.netty.noUnsafe` — gRPC's shade plugin relocates it. Confirmed via `javap -verbose PlatformDependent0.class` constant pool entry `#83`. |

Deploy to server:
```bash
scp build/libs/ai-router-*.jar run.sh brian@10.0.1.251:~/
ssh brian@10.0.1.251 './run.sh'
```

Override properties at runtime without rebuilding:
```bash
./run.sh --server.port=9090 --langchain4j.ollama.chat-model.model-name=llama3.1:8b
```

## Cluster topology

| Agent    | Model                | Node              | IP:port            |
|----------|----------------------|-------------------|--------------------|
| Planner  | llama3:70b           | Mac Pro           | 10.0.1.250:11434   |
| Coder    | qwen2.5-coder:7b     | 2018 Mac Mini     | 10.0.1.248:11434   |
| Critic 1 | qwen2.5:7b           | M4 Mini           | 10.0.1.251:11434   |
| Critic 2 | qwen2.5:7b           | M4 Mini           | 10.0.1.251:11434   |
| RAG/Fast | qwen2.5:7b           | M4 Mini (Ollama)  | 10.0.1.251:11434   |
| Images   | x/flux2-klein:4b     | M4 Mini (Ollama)  | 10.0.1.251:11434   |

The router itself runs on the M4 Mini at **10.0.1.251:8080**.

**Important:** FastAgent and RagAgent must use native Ollama (`:11434`), not Exo (`:52415`).
Exo passes raw Llama tool-call tokens through as text; native Ollama converts them to structured
`tool_calls` JSON that LangChain4j can intercept and execute.

## API endpoints

| Path                   | Method | Format              | Client           |
|------------------------|--------|---------------------|------------------|
| `/v1/messages`         | POST   | Anthropic           | Claude Code (stream:true supported) |
| `/v1/chat/completions` | POST   | OpenAI              | Continue.dev, React apps |
| `/v1/models`           | GET    | OpenAI              | Model enumeration |
| `/ollama/api/chat`     | POST   | Ollama              | OpenWebUI (string-concatenates base URL) |
| `/api/chat`            | POST   | Ollama              | Ollama CLI (Go resolver strips path prefix) |
| `/ollama/api/tags`     | GET    | Ollama              | OpenWebUI model list |
| `/api/tags`            | GET    | Ollama              | Ollama CLI model list |
| `/ollama/api/version`  | GET    | Ollama              | Version handshake |
| `/api/version`         | GET    | Ollama              | Version handshake (Ollama CLI) |
| `/mcp`                 | POST   | MCP JSON-RPC 2.0    | Claude Code MCP tools |
| `/mcp`                 | GET    | —                   | Returns 405 (no SSE stream) |
| `/images/{filename}`   | GET    | PNG                 | Serve generated images |
| `/api/status`          | GET    | JSON                | Dashboard health proxy |
| `/`                    | GET    | HTML                | Cluster dashboard |
| `/actuator/health`     | GET    | Spring              | Health check     |

## Routing logic

`DispatchService.dispatch()` uses a two-step strategy:

**Step 1 — Model name lookup**
If the request includes a model name that maps to a *specialist* category (`plan`, `code`,
`review`, `rag`), the request routes directly to that agent.

**Step 2 — FastAgent (default for everything else)**
All other requests go to `FastAgent` (qwen2.5:7b). FastAgent handles general chat; tool
invocations come through the MCP path or the `AnthropicController` tool_use detection.

### Model routing table

| Model name                                                  | Routes to | Notes |
|-------------------------------------------------------------|-----------|-------|
| `claude-opus-4-5/4-6`, `claude-sonnet-4-5/4-6`, `claude-haiku-4-5` | fast | Claude Code self-identification |
| `llama3:70b` / `planner`                                   | plan      | Explicit specialist |
| `qwen2.5-coder:7b` / `coder`                              | code      | Explicit specialist |
| `mistral:7b` / `deepseek-coder:6.7b` / `review` / `critic` | review   | Explicit specialist |
| `llama3.2:8b` / `qwen2.5:7b` / `fast` / `auto`            | fast      | FastAgent |
| `rag` / `documents`                                        | rag       | RAG agent + Qdrant |
| `image`                                                    | fast      | FastAgent path |

`auto` is the recommended OpenWebUI default — routes to FastAgent which handles general chat
and delegates image generation requests through the keyword-detection path.

## Streaming

`AnthropicController` and `OpenAiController` detect `"stream": true` and return
`text/event-stream` (SSE) responses.

**FastAgent path:** Proxies Ollama `/api/chat` stream in real time — tokens appear as they
are generated.

**Specialist paths (planner, coder, critics):** Synchronous inference; result wrapped as a
single SSE payload with correct stop events — client format is valid even without progressive
streaming.

**MCP tool_use:** When `AnthropicController` detects an MCP tool request (via
`ClusterMcpTools.findMcpTool()`), it emits a proper Anthropic `tool_use` SSE sequence
(`stop_reason: "tool_use"`). Claude Code then calls `POST /mcp tools/call` directly.
The tool result comes back as a `tool_result` follow-up `/v1/messages` request.

**Tool result narration:** `AnthropicService` inspects the `tool_result` follow-up to
determine how to respond. It walks the message history to find the assistant's `tool_use`
block, strips the `mcp__server__` prefix from the tool name, and looks up the matching
`ToolDefinition`. If `ToolDefinition.needsNarration()` is `true`, the result is sent to
qwen2.5:7b with a narration prompt so the LLM presents it conversationally. If `false`,
the result text is returned to Claude Code verbatim without any LLM pass.

Currently `needsNarration = true`: `get_weather_forecast` (structured markdown report).
Currently `needsNarration = false`: all cluster tools (`generate_image`, `deep_code_review`,
`review_file`, `review_directory`, `generate_with_plan`) and `hello_world`.

**Claude Code `<system-reminder>` stripping:** Claude Code injects its own meta-content
(`<system-reminder>` blocks, `<session>` wrappers) into every user message. `DispatchService.
stripSystemReminders()` removes these before the prompt reaches any model to prevent 20 KB+
prompt bloat.

## Tools

### MCP tools (via `com.lantz:mcpserver`)

The MCP server is provided by the **`com.lantz:mcpserver`** library (see `../mcpserver`).
`McpController` handles the JSON-RPC 2.0 protocol; `ClusterMcpTools` implements `McpToolProvider`
with a `List<ToolDefinition>` defining the four cluster tools.
`ClusterMcpTools` overrides `mcpServerName()` → `"private-cluster"` so the MCP `initialize`
handshake advertises a meaningful identity to Claude Code and other MCP clients.

Tool definitions live in `ClusterMcpTools` constructor, each created via `ToolDefinition.of()`:

| Tool | Input | Pipeline |
|------|-------|----------|
| `generate_image` | `prompt` | SCS enhancement → Ollama `/api/generate` → saves PNG → returns URL + inline base64 |
| `deep_code_review` | `code` | Coder suggestions → Critic 1 + 2 in parallel |
| `generate_with_plan` | `description` | Planner → Coder → Critic 1 + 2 in parallel |
| `review_directory` | `path` | Walks directory, chunks by package, full pipeline per chunk |

### Image prompt enhancement

Before sending to the image model, `ClusterTools.generateImage()` calls qwen2.5:7b with a
Subject-Context-Style (SCS) system prompt to enrich the bare user description into a detailed
single-paragraph prompt covering subject, context, and style. Adds 1–3 s; negligible against
Flux's 60–90 s generation time.

Controlled by `application.properties`:
```properties
# true  — enrich prompt via qwen2.5:7b before sending to Flux (default)
# false — send the raw user prompt directly (useful for A/B testing or pre-detailed prompts)
cluster.image.enhance-prompt=true
```

Override at runtime without rebuilding:
```bash
./run.sh --cluster.image.enhance-prompt=false
```

The log shows before/after on every generation:
```
INFO  ClusterTools.generateImage: enhancing prompt — original='a sunset over the ocean'
INFO  ClusterTools.generateImage: enhanced prompt  — result='A blazing sun descends toward...'
INFO  ClusterTools.generateImage: sending to model='x/flux2-klein:4b' (enhanced)
```

### Image serving

Generated images are saved to `/tmp/ai-router-images/` on the router machine and served at:
```
GET http://10.0.1.251:8080/images/{uuid}.png
```
`ClusterTools.generateImage()` returns the HTTP URL in its result string.

### Claude Code MCP configuration

MCP server config lives in **`~/.claude.json`** (not `~/.claude/settings.json`):
```json
{
  "mcpServers": {
    "private-cluster": {
      "type": "http",
      "url": "http://10.0.1.251:8080/mcp",
      "timeout": 600000
    }
  }
}
```
`timeout` is in milliseconds — image generation takes up to 90 s; `review_directory` on a
large project can take several minutes. Set to 600 000 (10 min).

### How MCP tool invocation works

Claude Code's MCP tool calls require a two-layer protocol:

1. Claude Code includes the tool definitions in every `/v1/messages` request
2. The AI model responds with a `tool_use` content block naming the tool
3. Claude Code calls `POST /mcp tools/call` with the tool name and arguments
4. Claude Code sends the `tool_result` back to `/v1/messages`

This only works when Claude Code is connected to the **real Anthropic API**. When connected
to the router (qwen2.5:7b), step 2 fails because qwen2.5:7b cannot return Anthropic-format
`tool_use` blocks. `AnthropicController` compensates by detecting tool requests via keyword
matching (`ClusterMcpTools.is*Request()`) and emitting synthetic `tool_use` SSE blocks so
Claude Code still calls `/mcp` correctly.

## RAG pipeline

Planner, Coder, and RagAgent have `EmbeddingStoreContentRetriever` wired. On every call,
LangChain4j queries Qdrant with the user prompt (embedded via AllMiniLmL6V2EmbeddingModel)
and prepends matching document chunks as context.

| Agent | Retriever | minScore | maxResults |
|-------|-----------|----------|------------|
| PlannerAgent | plannerRetriever | 0.72 | 5 |
| CoderAgent   | coderRetriever   | 0.75 | 5 |
| RagAgent     | ragRetriever     | 0.65 | 8 |

Qdrant runs on the NAS at `10.0.0.254:6334` (gRPC port — **not** 6333 which is REST).
Requires API key set in `application.properties` (`qdrant.api-key`).
The `documents` collection must exist before the router starts (384-dim cosine vectors for AllMiniLmL6V2).

## Chat memory

Each agent holds per-session history in `SessionMemoryStore` (30-minute idle eviction):

| Client       | Session ID source                          |
|--------------|--------------------------------------------|
| OpenWebUI    | `id` field in the OpenAI request body      |
| Claude Code  | SHA-256 hash of API key + hour bucket      |
| React app    | `X-Session-Id` request header              |
| Continue.dev | `null` — client sends full history inline  |

Memory limits: Planner and Coder `TokenWindowChatMemory(6144)`; others `TokenWindowChatMemory(4096)`.

## Warmup

`ModelWarmupService` fires on `ApplicationReadyEvent` and sends a `keep_alive: -1` request
to every Ollama node in parallel. This pre-loads all models into GPU memory before the first
user request and keeps them resident indefinitely (overriding Ollama's 5-minute idle eviction).
The ONNX embedding model is also pre-initialised on startup.

Set `OLLAMA_KEEP_ALIVE=-1` on the M4 Mini to prevent LangChain4j's real inference calls from
resetting the keep-alive timer back to 5 minutes:
```bash
launchctl setenv OLLAMA_KEEP_ALIVE -1  # macOS, then restart Ollama
```

## Access logging

Tomcat's access log is enabled and writes one line per request to `/tmp/ai-router-access.yyyy-MM-dd.log`:

```
2026-06-13 20:34:47 192.168.1.50 "POST /api/chat HTTP/1.1" 200 142 3821ms
2026-06-13 20:34:47 192.168.1.50 "GET /api/tags HTTP/1.1" 200 318 2ms
```

Fields: timestamp, client IP, request line, HTTP status, response bytes, elapsed ms.

Controlled by `application.properties`:
```properties
server.tomcat.accesslog.enabled=true
server.tomcat.accesslog.directory=/tmp
server.tomcat.accesslog.prefix=ai-router-access
server.tomcat.accesslog.suffix=.log
server.tomcat.accesslog.file-date-format=.yyyy-MM-dd
server.tomcat.accesslog.pattern=%{yyyy-MM-dd HH:mm:ss}t %a "%r" %s %b %Dms
server.tomcat.accesslog.rotate=true
server.tomcat.accesslog.rename-on-rotate=true
```

To tail live:
```bash
tail -f /tmp/ai-router-access.$(date +%Y-%m-%d).log
```

## Source layout

```
src/main/java/
├── com/lantz/airouter/
│   ├── AiRouterApplication.java
│   ├── agents/
│   │   ├── PlannerAgent.java       @AiService — llama3:70b, plannerRetriever
│   │   ├── CoderAgent.java         @AiService — qwen2.5-coder:7b, coderRetriever
│   │   ├── Critic1Agent.java       @AiService — mistral:7b
│   │   ├── Critic2Agent.java       @AiService — deepseek-coder:6.7b
│   │   ├── RagAgent.java           @AiService — qwen2.5:7b, ragRetriever
│   │   └── FastAgent.java          @AiService — qwen2.5:7b, general chat
│   ├── config/
│   │   └── ClusterConfig.java      OllamaChatModel beans, QdrantClient,
│   │                               plannerRetriever/coderRetriever/ragRetriever
│   ├── controller/
│   │   ├── DashboardStatusController.java  GET /api/status health proxy
│   │   └── ImageController.java            GET /images/{filename}
│   ├── mcp/
│   │   ├── ExternalMcpRegistry.java  scans classpath:/mcp/*.jar, launches subprocesses
│   │   └── McpClientSupport.java     connects to one MCP server, executes tool calls
│   ├── memory/
│   │   ├── ChatMemoryConfig.java     ChatMemoryProvider beans per agent
│   │   └── SessionMemoryStore.java   ConcurrentHashMap with 30-min idle eviction
│   ├── service/
│   │   └── ClusterService.java       implements DispatchService; routes to agents
│   ├── utils/
│   │   ├── ClusterMcpTools.java      implements McpToolProvider; internal + external tools
│   │   └── ClusterTools.java         tool implementations: generateImage, deepCodeReview,
│   │                                 generateWithPlan, reviewDirectory
│   └── warmup/
│       └── ModelWarmupService.java   pre-loads all models at startup, sets keep_alive=-1
│
└── com/lantz/protocol/              ← generic protocol layer (target: com.lantz:mcpserver)
    ├── interfaces/
    │   ├── DispatchService.java      interface: route prompt → response
    │   └── LocalConfig.java          interface: deployment-specific config
    ├── utils/
    │   ├── FormatAdapter.java        Anthropic ↔ OpenAI ↔ Ollama wire-format translation
    │   ├── ProtocolUtils.java        Ollama streaming + MCP tool arg/result helpers
    │   └── SessionIdExtractor.java   per-client session ID strategy
    ├── anthropic/
    │   ├── AnthropicController.java  POST /v1/messages
    │   ├── AnthropicService.java     Anthropic SSE logic, tool_use detection/dedup
    │   └── AnthropicUtils.java       prompt sanitisation, slash-command parsing
    ├── ollama/
    │   ├── OllamaController.java     POST /ollama/api/chat, GET /ollama/api/tags
    │   └── OllamaService.java        Ollama NDJSON logic, MCP tool detection
    └── openai/
        ├── OpenAiController.java     POST /v1/chat/completions, GET /v1/models
        └── OpenAiService.java        OpenAI SSE logic

src/main/resources/
├── application.properties            All cluster config
├── mcp/
│   └── mcpsample-1.0.0.jar          bundled weather MCP subprocess
└── static/index.html                 Cluster dashboard
```

## Protocol package design

The `com.lantz.protocol` package contains generic wire-format protocol code with no
dependency on the private cluster. Classes are annotated with `@ConditionalOnMissingClass`
for themselves — this is a no-op today but prepares for moving the package to the
`com.lantz:mcpserver` library, where consuming applications can override any class by
providing their own implementation on the classpath.

See `CONTROLLER_REFACTOR_PLAN.md` for the full migration plan.

## Wiring mode

All `@AiService` interfaces use `wiringMode = AiServiceWiringMode.EXPLICIT` because there are
five `OllamaChatModel` beans. Without EXPLICIT, LangChain4j throws an ambiguity error at startup.

| Interface    | chatModel     | chatMemoryProvider    | contentRetriever  | Notes |
|--------------|---------------|-----------------------|-------------------|-------|
| PlannerAgent | plannerModel  | plannerMemoryProvider | plannerRetriever  | minScore=0.72, maxResults=5 |
| CoderAgent   | coderModel    | coderMemoryProvider   | coderRetriever    | minScore=0.75, maxResults=5 |
| Critic1Agent | critic1Model  | critic1MemoryProvider | —                 | mistral:7b |
| Critic2Agent | critic2Model  | critic2MemoryProvider | —                 | deepseek-coder:6.7b |
| RagAgent     | fastModel     | ragMemoryProvider     | ragRetriever      | minScore=0.65, maxResults=8 |
| FastAgent    | fastModel     | fastMemoryProvider    | —                 | qwen2.5:7b |

No `@Tool` annotations or `tools = {…}` wiring — tool invocations go through the MCP path.

## Client connection settings

**Claude Code:**
```bash
export ANTHROPIC_BASE_URL=http://10.0.1.251:8080
export ANTHROPIC_API_KEY=local
export ANTHROPIC_MODEL=claude-sonnet-4-6   # any claude-* routes to FastAgent
```

**Continue.dev** (`~/.continue/config.json`):
```json
{
  "models": [{
    "title": "Private Cluster",
    "provider": "openai",
    "model": "auto",
    "apiBase": "http://10.0.1.251:8080/v1",
    "apiKey": "local"
  }]
}
```

**OpenWebUI:** Set Ollama Base URL to `http://10.0.1.251:8080`, default model `auto`.

**Ollama CLI:** Go's URL resolver strips the `/ollama` path prefix, so use the bare host:
```bash
OLLAMA_HOST=http://10.0.1.251:8080 ollama list
OLLAMA_HOST=http://10.0.1.251:8080 ollama run auto
```

**React / React Native:**
```js
const client = new OpenAI({
  baseURL: 'http://10.0.1.251:8080/v1',
  apiKey: 'local',
  dangerouslyAllowBrowser: true,
});
// Include X-Session-Id header for memory continuity
```

## Key dependency notes

- **LangChain4j BOM `1.0.0-beta1`** — use this exact version string.
- **`com.lantz:mcpserver:1.2.0`** — the MCP server library (see `../mcpserver`). Published to
  `~/.m2`. Rebuild and republish with `cd ../mcpserver && ./gradlew publishToMavenLocal` if
  `McpController`, `McpToolProvider`, or `ToolDefinition` change.
- **`langchain4j-embeddings-all-minilm-l6-v2`** — bundles an ONNX model (~80 MB). Expected.
- **`OllamaImageModel`** does not exist in 1.0.0-beta1. Image generation calls Ollama's
  `/api/generate` directly via `java.net.http.HttpClient` with `HTTP_1_1` forced (Ollama's
  HTTP/2 implementation silently drops large image responses).
- **Qdrant gRPC port is 6334**, not 6333 (REST). Connecting to 6333 returns HTTP/1.1 text
  and gRPC throws "First received frame was not SETTINGS" (hex `485454502f` = `HTTP/`).
