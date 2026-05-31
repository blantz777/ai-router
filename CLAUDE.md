# Private AI Cluster — LangChain4j Router

Spring Boot 3.5.3 application that acts as the single entry point for all AI clients on the LAN.
Accepts OpenAI, Anthropic, and Ollama wire formats and routes to the correct agent on the correct
cluster node.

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
| RAG/Fast | llama3.2:8b          | M4 Mini (Ollama)  | 10.0.1.251:11434   |
| Images   | x/flux2-klein:4b     | M4 Mini (Ollama)  | 10.0.1.251:11434   |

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

`RouterController.dispatch()` uses a two-step strategy:

**Step 1 — Explicit model alias (registry lookup)**
If the request includes a model name that maps to a *specialist* category (`plan`, `code`,
`review`, `rag`) in the alias registry, the request is routed directly to that agent. This
represents genuine user intent — the user explicitly chose a specific model.

**Step 2 — FastAgent (default for everything else)**
All other requests go to `FastAgent` (llama3.2:8b). FastAgent has `ClusterTools` wired in via
`@Tool`, so its LLM reads the tool descriptions and decides autonomously whether to call
`generateImage`, `deepCodeReview`, `generateWithPlan`, `reviewDirectory`, or just respond
directly. No keyword matching or classifier inference is required.

### Why Claude model names route to FastAgent

Claude Code always sends its own model name (e.g. `claude-sonnet-4-6`) in every request.
This carries no routing intent — it is just Claude's self-identification. All `claude-*` entries
in the registry map to `"fast"` so every request from Claude Code reaches FastAgent and its
tools. Using an Ollama model alias is the correct way to explicitly target a specialist agent.

### Model alias registry

All registry keys are exposed as model names in `/v1/models` and `/ollama/api/tags`.

| Alias / model name          | Routes to | Notes |
|-----------------------------|-----------|-------|
| `claude-opus-4-5/4-6`       | fast      | Claude Code self-identification |
| `claude-sonnet-4-5/4-6`     | fast      | Claude Code self-identification |
| `claude-haiku-4-5`          | fast      | Claude Code self-identification |
| `llama3:70b` / `planner`    | plan      | Explicit specialist request |
| `qwen2.5-coder:32b` / `coder` | code    | Explicit specialist request |
| `mistral:7b` / `deepseek-coder:6.7b` / `review` / `critic` | review | Explicit specialist request |
| `llama3.2:8b` / `fast`      | fast      | FastAgent with tools |
| `auto`                      | fast      | Recommended OpenWebUI default |
| `rag` / `documents`         | rag       | RAG agent with Qdrant |
| `image`                     | fast      | FastAgent (generateImage @Tool fires) |

## Tools

Tools are available via two complementary paths.

### Path 1 — MCP tools (explicit invocation from Claude Code)

`McpController` exposes the cluster's multi-agent pipeline as MCP tools using **JSON-RPC 2.0
over the Streamable HTTP transport**. All messages go to `POST /mcp`. Tool results are wrapped
in the standard MCP content envelope `{"content":[{"type":"text","text":"..."}],"isError":false}`.
Image results include an additional `{"type":"image","data":"<base64>","mimeType":"image/png"}` block.

| Tool | Input | Pipeline |
|------|-------|----------|
| `deep_code_review` | `code` — source snippet or file | Coder → Critic 1 + Critic 2 in parallel |
| `generate_with_plan` | `description` — feature spec | Planner → Coder → Critic 1 + 2 in parallel |
| `review_directory` | `path` — absolute path on the router machine | Walks directory, chunks by package, runs Coder → Critic 1 + 2 on each chunk |
| `generate_image` | `prompt` — image description | Direct Ollama `/api/generate` on M4 Mini; returns inline PNG |

Invoke explicitly: *"Use deep_code_review on this function: …"* or *"Use generate_image to draw …"*

### Path 2 — @Tool methods (natural-language invocation via chat API)

`ClusterTools` (`@Component("clusterTools")`) exposes the same capabilities as LangChain4j
`@Tool`-annotated methods wired into `FastAgent` and `RagAgent`. When a user's message reaches
FastAgent, the LLM reads the tool descriptions and calls the appropriate tool automatically —
no explicit invocation syntax required.

| `@Tool` method | Behaviour |
|---|---|
| `generateImage(prompt)` | Calls Ollama on M4 Mini, saves PNG to `/tmp/ai-router-images/<uuid>.png`, returns the file path |
| `deepCodeReview(code)` | Coder improvements → Critic 1 + 2 in parallel; returns structured report |
| `generateWithPlan(description)` | Planner → Coder → Critic 1 + 2 in parallel; returns plan + code + reviews |
| `reviewDirectory(path)` | Walks directory server-side, chunks by package, full pipeline per chunk |

**Tools are only wired into FastAgent and RagAgent.** Only `llama3.2:8b` supports the Ollama
tools API. PlannerAgent, CoderAgent, Critic1Agent, and Critic2Agent do not have tools wired —
sending a tools list to their models returns HTTP 400.

### Claude Code MCP configuration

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

### MCP protocol details

The server implements MCP `2024-11-05`:
- `initialize` — returns capabilities and assigns an `Mcp-Session-Id` header
- `notifications/initialized` — acknowledged with `202 No Content` (no body)
- `ping` — empty result object
- `tools/list` — returns tool catalogue with `inputSchema`
- `tools/call` — dispatches to the agent pipeline; returns `content[].text`
- `GET /mcp` — returns `405` to indicate no SSE subsidiary channel; client uses request/response mode only

The `Mcp-Session-Id` assigned at `initialize` is used as the `@MemoryId` for all subsequent
agent calls from that session, giving Claude Code continuity across tool calls.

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
`TokenWindowChatMemory(4096)` except Fast/RAG which use `MessageWindowChatMemory(6)`.

## Source layout

```
src/main/java/com/lantz/airouter/
├── AiRouterApplication.java          Spring Boot entry point
├── config/
│   └── ClusterConfig.java            OllamaChatModel beans, model alias registry,
│                                     QdrantClient bean, plannerRetriever / coderRetriever / ragRetriever beans
├── agents/
│   ├── PlannerAgent.java             @AiService — task decomposition (llama3:70b)
│   ├── CoderAgent.java               @AiService — code generation (qwen2.5-coder:32b)
│   ├── Critic1Agent.java             @AiService — correctness & bugs (mistral:7b)
│   ├── Critic2Agent.java             @AiService — design quality & security (deepseek-coder:6.7b)
│   ├── RagAgent.java                 @AiService — document Q&A via Qdrant (llama3.2:8b + tools)
│   └── FastAgent.java                @AiService — general chat + tools (llama3.2:8b)
├── memory/
│   ├── ChatMemoryConfig.java         ChatMemoryProvider beans per agent
│   ├── SessionMemoryStore.java       ConcurrentHashMap store with eviction
│   └── SessionIdExtractor.java       Per-client session ID strategy
├── tools/
│   └── ClusterTools.java             @Tool methods: generateImage, deepCodeReview,
│                                     generateWithPlan, reviewDirectory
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
export ANTHROPIC_MODEL=claude-sonnet-4-6   # any claude-* name works; all route to FastAgent
```

Also add the MCP server to `~/.claude/settings.json` (see MCP section above).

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

**OpenWebUI:** Set Ollama Base URL to `http://10.0.1.251:8080/ollama`, then select `auto`
as the default model. Use the Ollama model name aliases (`llama3:70b`, `qwen2.5-coder:32b`,
etc.) when you specifically want a particular specialist agent.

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
- **FastAgent / RagAgent must use native Ollama (`:11434`), not Exo (`:52415`).** Exo does not
  implement the Ollama tools API correctly — it passes the model's raw Llama special tokens
  (`<|python_tag|>...<|eom_id|>`) through as text instead of converting them to structured
  `tool_calls` JSON. LangChain4j therefore never sees a tool call to execute and the tokens
  leak into the response. Native Ollama parses those tokens and returns proper `tool_calls`.
- The `langchain4j-embeddings-all-minilm-l6-v2` artifact bundles an ONNX model (~80 MB added
  to the fat JAR). This is expected — the RAG agent needs it for local embedding without an
  external service.
- Target runtime: Java 21+. Bytecode compiled at `--release 21`; runs on Java 21–25+.
- `OllamaImageModel` does not exist in `langchain4j-ollama:1.0.0-beta1`. Image generation
  uses `java.net.http.HttpClient` to call Ollama's `/api/generate` endpoint directly — the
  same underlying HTTP call the class would make.

## Wiring mode

All `@AiService` interfaces use `wiringMode = AiServiceWiringMode.EXPLICIT`. This is required
because there are five `OllamaChatModel` beans in the Spring context (plannerModel, coderModel,
critic1Model, critic2Model, fastModel). Without EXPLICIT, LangChain4j's AUTOMATIC mode fails at
startup with an ambiguity error. Each interface names every bean it needs:

| Interface    | chatModel     | chatMemoryProvider    | contentRetriever  | tools        | Notes                              |
|--------------|---------------|-----------------------|-------------------|--------------|-------------------------------------|
| PlannerAgent | plannerModel  | plannerMemoryProvider | plannerRetriever  | —            | minScore=0.72, maxResults=5        |
| CoderAgent   | coderModel    | coderMemoryProvider   | coderRetriever    | —            | minScore=0.75, maxResults=5        |
| Critic1Agent | critic1Model  | critic1MemoryProvider | —                 | —            | mistral:7b — no tools API          |
| Critic2Agent | critic2Model  | critic2MemoryProvider | —                 | —            | deepseek-coder:6.7b — no tools API |
| RagAgent     | fastModel     | ragMemoryProvider     | ragRetriever      | clusterTools | minScore=0.65, maxResults=8        |
| FastAgent    | fastModel     | fastMemoryProvider    | —                 | clusterTools | llama3.2:8b supports tools ✓       |

**ContentRetriever behaviour:** LangChain4j automatically queries Qdrant on every call to an
agent that has a retriever wired. If retrieved chunks score above `minScore`, they are prepended
to the prompt as context. If nothing meets the threshold, the model answers from training
knowledge alone. This means Planner and Coder receive project-relevant context on every request
regardless of how they were routed — classifier accuracy is not required for RAG augmentation.
