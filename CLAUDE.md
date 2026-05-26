# Private AI Cluster — LangChain4j Router

Spring Boot 3.3 application that acts as the single entry point for all AI clients on the LAN.
Accepts OpenAI, Anthropic, and Ollama wire formats; classifies the incoming prompt; routes to the
correct agent on the correct cluster node.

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
| `--enable-native-access=ALL-UNNAMED` | ONNX Runtime 1.20.0 | Loads a bundled `.dylib`/`.so` via `System::load` — module system blocks this without the flag |
| `-Dio.grpc.netty.shaded.io.netty.noUnsafe=true` | gRPC Netty shaded 1.73.0 | Prevents shaded Netty from acquiring `sun.misc.Unsafe`, so `objectFieldOffset()` (terminally deprecated, Java 21+) is never called. **The property name is not `io.netty.noUnsafe`** — gRPC's shade plugin relocates the property name along with the class names. Confirmed by inspecting constant pool entry `#83` of `PlatformDependent0.class` inside the jar. |

To deploy to the server: copy the JAR and `run.sh` together, then:

```bash
scp build/libs/ai-router-*.jar run.sh brian@10.0.1.251:~/
ssh brian@10.0.1.251 './run.sh'
```

To override properties at launch without rebuilding:

```bash
./run.sh --server.port=9090 --cluster.macpro.url=http://10.0.1.250:11434
```

## Cluster topology

| Agent    | Model                | Node              | IP:port            |
|----------|----------------------|-------------------|--------------------|
| Planner  | llama3:70b           | Mac Pro           | 10.0.1.250:11434   |
| Coder    | qwen2.5-coder:32b    | 2018 Mac Mini     | 10.0.1.248:11434   |
| Critic 1 | mistral:7b           | Intel Mini #1     | 10.0.1.252:11434   |
| Critic 2 | deepseek-coder:6.7b  | Intel Mini #2     | 10.0.1.253:11434   |
| RAG/Fast | llama3.2:8b          | M4 Mini (Exo)     | 10.0.1.251:52415   |

The router itself runs on the M4 Mini at **10.0.1.251:8080**.

## API endpoints

| Path                   | Method | Format              | Client           |
|------------------------|--------|---------------------|------------------|
| `/v1/chat/completions` | POST   | OpenAI              | Continue.dev, React apps |
| `/v1/messages`         | POST   | Anthropic           | Claude Code      |
| `/v1/models`           | GET    | OpenAI              | Model enumeration |
| `/ollama/api/chat`     | POST   | Ollama              | OpenWebUI        |
| `/ollama/api/tags`     | GET    | Ollama              | OpenWebUI model list |
| `/mcp`                 | POST   | MCP JSON-RPC 2.0    | Claude Code MCP tools |
| `/mcp`                 | GET    | —                   | Returns 405 (no SSE stream) |
| `/api/status`          | GET    | JSON                | Dashboard health proxy |
| `/`                    | GET    | HTML                | Cluster dashboard |
| `/actuator/health`     | GET    | Spring              | Health check     |

## Routing logic

`RouterController` first checks if the request includes a known model alias (e.g. `llama3:70b` →
Planner, `qwen2.5-coder:32b` → Coder) and short-circuits routing if so. Otherwise it calls
`FastAgent.classify(prompt)` which returns one of: `code | plan | review | rag | fast`.

`review` routing invokes **both** Critic agents in parallel via `CompletableFuture` and
concatenates their feedback before returning.

## Tools — two access paths

Tools are available via **two complementary paths**:

### 1. MCP tools (explicit invocation from Claude Code)

`McpController` exposes the cluster's multi-agent pipeline as MCP tools using **JSON-RPC 2.0
over the Streamable HTTP transport**.  All messages go to `POST /mcp`. Tool results are wrapped
in the standard MCP content envelope `{"content":[{"type":"text","text":"..."}],"isError":false}`.
Image results include an additional `{"type":"image","data":"<base64>","mimeType":"image/png"}` block.

| Tool | Input | Pipeline |
|------|-------|----------|
| `deep_code_review` | `code` — source snippet or file | Coder → Critic 1 + Critic 2 in parallel |
| `generate_with_plan` | `description` — feature spec | Planner → Coder → Critic 1 + 2 in parallel |
| `review_directory` | `path` — absolute path on the router machine | Walks directory, chunks by package, runs Coder → Critic 1 + 2 on each chunk, returns one report section per package |
| `generate_image` | `prompt` — image description | Direct Ollama `/api/generate` on M4 Mini; returns inline PNG |

Invoke explicitly: *"Use deep_code_review on this function: …"* or *"Use generate_image to draw …"*

### 2. Agent tools (natural-language invocation via chat API)

`ClusterTools` (`@Component("clusterTools")`) exposes the same capabilities as LangChain4j
`@Tool`-annotated methods.  Every `@AiService` agent is wired with `tools = {"clusterTools"}`,
so they can call tools automatically when a user request warrants it — no explicit invocation
syntax required.

| @Tool method | Behaviour |
|---|---|
| `generateImage(prompt)` | Calls Ollama on M4 Mini, saves PNG to `/tmp/ai-router-images/<uuid>.png`, returns the file path |

Natural-language example: *"Generate an image of a mountain at sunset"* — the agent classifies
this as a creative request, calls `generateImage`, and describes the saved file in its reply.

### Claude Code configuration

Add to `~/.claude/settings.json`:

```json
{
  "mcpServers": {
    "private-cluster": {
      "url": "http://10.0.1.251:8080/mcp"
    }
  }
}
```

After restarting Claude Code, the tools appear automatically. Invoke them naturally:
- *"Use deep_code_review on this function: ..."*
- *"Use generate_with_plan to implement a Redis-backed rate limiter"*
- *"Use review_directory on /Users/brian/git/myproject/src/main/java"*

`review_directory` runs entirely server-side — the router reads the files directly from its
own filesystem. Expect **1–3 minutes per package** (3 model calls per chunk: Coder then
Critics in parallel). A 4-package project takes roughly 5–12 minutes end to end.

### Protocol details

The server implements MCP `2024-11-05`:
- `initialize` — returns capabilities and assigns an `Mcp-Session-Id` header
- `notifications/initialized` — acknowledged with `202 No Content` (no body)
- `ping` — empty result object
- `tools/list` — returns tool catalogue with `inputSchema`
- `tools/call` — dispatches to the agent pipeline; returns `content[].text`
- `GET /mcp` — returns `405` to indicate no SSE subsidiary channel; client uses
  request/response mode only

The `Mcp-Session-Id` assigned at `initialize` is used as the `@MemoryId` for all
subsequent agent calls from that session, giving Claude Code continuity across tool calls.

## Chat memory

Each agent holds per-session conversation history in `SessionMemoryStore` (a
`ConcurrentHashMap` with 30-minute idle eviction). Session IDs are derived per client type:

| Client       | Session ID source                          |
|--------------|--------------------------------------------|
| OpenWebUI    | `id` field in the OpenAI request body      |
| Claude Code  | SHA-256 hash of API key + hour bucket      |
| React app    | `X-Session-Id` request header              |
| Continue.dev | `null` — client sends full history inline  |

Memory limits: Planner and Coder use `TokenWindowChatMemory(6144)`; all others use
`TokenWindowChatMemory(4096)` except Fast which uses `MessageWindowChatMemory(6)`.

## Source layout

```
src/main/java/com/lantz/airouter/
├── AiRouterApplication.java          Spring Boot entry point
├── config/
│   └── ClusterConfig.java            OllamaChatModel beans + Qdrant ContentRetriever
├── agents/
│   ├── PlannerAgent.java             @AiService — task decomposition
│   ├── CoderAgent.java               @AiService — code generation
│   ├── Critic1Agent.java             @AiService — correctness & bugs
│   ├── Critic2Agent.java             @AiService — design quality & security
│   ├── RagAgent.java                 @AiService — document Q&A via Qdrant
│   └── FastAgent.java                @AiService — simple chat + classifier
├── memory/
│   ├── ChatMemoryConfig.java         ChatMemoryProvider beans per agent
│   ├── SessionMemoryStore.java       ConcurrentHashMap store with eviction
│   └── SessionIdExtractor.java       Per-client session ID strategy
├── tools/
│   └── ClusterTools.java             @Tool methods wired into all agents (image gen etc.)
└── router/
    ├── FormatAdapter.java            OpenAI ↔ Anthropic ↔ Ollama translation
    ├── RouterController.java         All three API formats + dispatch logic
    ├── McpController.java            MCP tool endpoints (JSON-RPC 2.0 / Streamable HTTP)
    └── DashboardStatusController.java  /api/status health proxy

src/main/resources/
├── application.properties            All cluster config (URLs, models, timeouts)
└── static/index.html                 Cluster dashboard served at /
```

## Client connection settings

**Claude Code:**
```bash
export ANTHROPIC_BASE_URL=http://10.0.1.251:8080
export ANTHROPIC_API_KEY=local
export ANTHROPIC_MODEL=llama3:70b
```

**Continue.dev** (`~/.continue/config.json`):
```json
{
  "models": [{
    "title": "Private Cluster",
    "provider": "openai",
    "model": "private-cluster",
    "apiBase": "http://10.0.1.251:8080/v1",
    "apiKey": "local"
  }]
}
```

**OpenWebUI:** Set Ollama Base URL to `http://10.0.1.251:8080/ollama`

**React / React Native:**
```js
const client = new OpenAI({
  baseURL: 'http://10.0.1.251:8080/v1',
  apiKey: 'local',
  dangerouslyAllowBrowser: true,
});
// Include X-Session-Id header on every request for memory continuity
```

## Key dependency notes

- LangChain4j BOM `1.0.0-beta1` — the `1.x` series is still in beta; use this exact version string.
- The `langchain4j-embeddings-all-minilm-l6-v2` artifact bundles an ONNX model (~80 MB added
  to the fat JAR). This is expected — the RAG agent needs it for local embedding without an
  external service.
- Target runtime: Java 21+. Bytecode compiled at `--release 21`; runs on Java 21–25+.

## Wiring mode

All `@AiService` interfaces use `wiringMode = AiServiceWiringMode.EXPLICIT`. This is required
because there are five `OllamaChatModel` beans in the Spring context (plannerModel, coderModel,
critic1Model, critic2Model, fastModel). Without EXPLICIT, LangChain4j's AUTOMATIC mode fails at
startup with an ambiguity error. Each interface names every bean it needs:

| Interface    | chatModel     | chatMemoryProvider    | contentRetriever | tools        | Notes                              |
|--------------|---------------|-----------------------|------------------|--------------|-------------------------------------|
| PlannerAgent | plannerModel  | plannerMemoryProvider | —                | —            | llama3:70b doesn't support tools   |
| CoderAgent   | coderModel    | coderMemoryProvider   | —                | —            | qwen2.5-coder:32b — no tools API   |
| Critic1Agent | critic1Model  | critic1MemoryProvider | —                | —            | mistral:7b — no tools API          |
| Critic2Agent | critic2Model  | critic2MemoryProvider | —                | —            | deepseek-coder:6.7b — no tools API |
| RagAgent     | fastModel     | ragMemoryProvider     | contentRetriever | clusterTools | llama3.2:8b supports tools ✓       |
| FastAgent    | fastModel     | fastMemoryProvider    | —                | clusterTools | llama3.2:8b supports tools ✓       |

Only `llama3.2:8b` (the fast/RAG model) supports the Ollama tools API. All image generation
requests must therefore route to `fast`. The classifier prompt explicitly maps image generation
words to the `fast` category to guarantee this even when the user's default model is `llama3:70b`.
