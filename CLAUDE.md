# Private AI Cluster — LangChain4j Router

Spring Boot 4.2.0 application that acts as the single entry point for all AI clients on the LAN.
Accepts OpenAI, Anthropic, Ollama, and Gemini wire formats (via `com.lantz:frontend-protocols`);
routes to the correct LangChain4j agent on the correct cluster node (or proxies to a cloud
backend); exposes MCP tools via the `com.lantz:mcpserver` library.

Dated change history and incident write-ups live in
[`documentation/HISTORY.md`](documentation/HISTORY.md); this file describes the code as it is.

Spock (chat web app, `~/git/ai/spock`) and the Mealie recipe helper (`~/git/ai/mealie-helper`) are
separate services. The router only allows Spock's origin (`cluster.spock.url`) on `/v1/**` (CORS)
and redirects `/chat` there (`config/SpockWebConfig`), and redirects `/mealie` to
`cluster.mealie-helper.url` (`config/MealieHelperWebConfig`).

## Build & run

Build through the composite build in `~/git/ai/cluster-build`, which substitutes every `com.lantz:*`
library with its sibling's source (no publish step):

```bash
cd ~/git/ai/cluster-build
./check-all.sh ai-router           # Spotless, PMD, tests, coverage for the router
./check-all.sh frontend-protocols  # a library + everything that depends on it (incl. the router)
./gradlew :ai-router:bootJar       # build/libs/ai-router-0.0.1-SNAPSHOT.jar
```

`./gradlew bootJar` inside this directory also works; it then resolves the library snapshots from
the `ai` org's Maven registry on Forgejo (repository from `lantz.app-conventions`, credentials
`forgejoMavenUser` / `forgejoMavenToken` in `~/.gradle/gradle.properties`), where CI publishes each
library after a passing push to its master.

```bash
./run.sh               # launch with the required JVM flags (see below)
./run.sh -d            # enable remote debugging on port 5005 (suspends until debugger attaches)
./run.sh -d 5006       # remote debugging on a custom port (a number right after -d)
```

**Always use `run.sh` instead of a bare `java -jar`.** Two embedded native libraries
require JVM flags that cannot be embedded in the JAR manifest:

| Flag | Library | Reason |
|---|---|---|
| `--enable-native-access=ALL-UNNAMED` | ONNX Runtime 1.23.2 | Loads a bundled `.dylib`/`.so` via `System::load` |
| `-Dio.grpc.netty.shaded.io.netty.noUnsafe=true` | gRPC Netty shaded 1.84.1 | Prevents shaded Netty from acquiring `sun.misc.Unsafe`. The property is **not** `io.netty.noUnsafe` — gRPC's shade plugin relocates it. Confirmed via `javap -verbose PlatformDependent0.class` constant pool entry `#83`. |

On **JDK 26+** only, `run.sh` also adds `--enable-final-field-mutation=ALL-UNNAMED` (detected at
launch via `java -XshowSettings:properties`, so it's a no-op and safe to leave in on older JDKs; the router runs on JDK 27, so it is active).
Jackson reflectively mutates the final `jsonrpc` field on `dev.langchain4j.mcp.protocol.
McpJsonRpcMessage` when deserializing (no matching `@JsonCreator`), which JDK 26 warns about
under [JEP 500](https://openjdk.org/jeps/500) and will eventually block outright. This is a
langchain4j-mcp issue, not ours — the flag is a stopgap, not a fix; watch upstream for a real fix
(a constructor-based deserializer) before it becomes a hard error in a later JDK.

**Deploy / restart** (the user does these; Claude does not): `./deploy.sh` runs `check-all.sh` for
the router and its libraries, builds mcpsample + the router through `~/git/ai/cluster-build`, copies
the jar and `run.sh` to `~/ai-env/router`, installs `cluster-build/config/cluster.properties` as
`~/ai-env/cluster/cluster.properties`, then calls `./restart.sh`. `restart.sh` restarts the launchd system
daemon `com.lantz.ai-router` (`deploy/com.lantz.ai-router.plist`; one-time install steps are in
its header) through `cluster-build/ops/restart-service.sh` and waits for `/api/status`. Redirect
their output to a file; never pipe it. Do **not** start the router with `ssh host ./run.sh` —
macOS Local Network privacy drops the JVM's LAN connections ("No route to host", kernel log
`tcp drop ... reason: NECP`) once the ssh session that launched it logs out, while loopback and
internet traffic keep working.

Override properties at runtime without rebuilding:
```bash
./run.sh --server.port=9090 --cluster.image.enhance-prompt=false
```

## Configuration files

`application.properties` imports the other files (`spring.config.import`), in this order:
`cluster.properties`, `mcp.properties`, `tools.properties` (plugins, skills, tools),
`backends.properties`, `rag.properties` (Qdrant, reranker, retrievers), `memory.properties`,
`image.properties`, `dashboard.properties`, `jobs.properties`, and last
`optional:file:${cluster.config:~/ai-env/cluster/cluster.properties}`. The classpath `cluster.properties`
holds topology defaults; the external file (canonical copy:
`~/git/ai/cluster-build/config/cluster.properties`) overrides them, so moving a host or swapping a
model is an edit there plus a restart, not a rebuild.

## Cluster topology

Topology is **property-driven**: hosts, models per role and `num_ctx` per model are
`cluster.ollama.*`, `cluster.model.*` and `cluster.num-ctx.*` in `cluster.properties`, referenced
by the `backends[*]` block in `backends.properties` (one entry per backend, in failover-priority
order). `BackendRegistry` discovers each node's live models at startup and re-discovers every
`backends.refresh-interval-ms` (default 5 min), or immediately via `POST /api/admin/refresh`.

| id                | role     | node key (`cluster.ollama.*`) | model key (`cluster.model.*`) |
|-------------------|----------|-------------------------------|-------------------------------|
| ultra-strong      | brainiac | `ultra128` (defiant)          | `brainiac`                    |
| ultra-plan        | plan     | `ultra64`                     | `plan`                        |
| ultra-code        | code     | `ultra64`                     | `code`                        |
| macstudio-critic1 | review   | `m2max`                       | `critic`                      |
| ultra64-critic2   | review   | `ultra64` (same model as plan; runs beside critic 1, Ai-router#20) | `critic` |
| ultra-fast        | fast     | `ultra128` (defiant)          | `fast`                        |
| m2max-vision      | vision   | `m2max`                       | `vision`                      |
| apple-defiant     | apple    | `cluster.apple.defiant.url`   | `system` (Apple on-device, 4K) |
| apple-shuttle     | apple    | `cluster.apple.shuttle.url`   | `system` (Apple on-device, 8K) |

At the time of writing that is: defiant (M1 Ultra 128GB, `defiant.blantz.net`) runs the router
(:8080, `~/ai-env/router`), brainiac `gpt-oss:120b` and fast `qwen3.5:4b` on one Ollama (:11434), the
image-only Ollama (:11435, `cluster.ollama.image.url`, `x/flux2-klein:4b`) and the reranker
(:8090); the M1 Ultra 64GB (10.0.1.246) runs plan `qwen3.6:35b-mlx` and code `qwen3.8:27b-mlx`;
the M2 Max (10.0.1.247) runs critics + vision on `qwen3.6:35b-mlx` and Whisper; mini3 (10.0.1.248)
runs ingest-watcher and SearXNG; Qdrant is on the NAS (10.0.0.254). Check `cluster.properties`
rather than trusting this paragraph.

**Outside access.** Apache on `www.blantz.net` (the user's own server, not managed from here) passes
`/router/v1/` on to this router's `/v1/` behind Basic auth, for Spock's page at `/spock/`. Only the
user signs in there, so the router still has one user. The public apps (`/music/`, `/posters/`,
`/spot/`) reach the router from defiant itself, never through that address; `/v1/images/art` and
`/v1/audio/music` are theirs to call. The workspace `CLAUDE.md` has the whole picture.

Notes that still matter when changing models:

- Backends sharing one host+model must send the same `num-ctx`: Ollama reloads a model whenever
  `num_ctx` changes. Keep `ollama.stream.num-ctx` equal to the fast backend's.
- Vision shares the critics' loaded model on the M2 Max. Its gate takes one request at a time, so
  a vision request waits for a critic call already running, but goes ahead of queued ones
  ("Node gates"). The vision passthrough sends `reasoning_effort: "none"` (Ollama's OpenAI endpoint ignores
  `think: false`), and the critic beans set `.think(false)` (with thinking on, the model spent the
  whole output budget reasoning).
- A commented-out `ultra-strong` entry on the 64GB Ultra is kept in `backends.properties` as a
  cold fallback (`documentation/historical/cluster-m1-ultra2-128gb-strong-dedication.md`).
- Cloud backends (OpenAI/Anthropic/Gemini) can be appended as additional `backends[*]` entries and
  are reached via `ProxyService`.
- A blank `url` turns a backend off (it is left out of the registry). `backends[*].models` limits
  which discovered models a backend serves; `backends[*].context-tokens` is its context window, for
  routes that choose by prompt size.

### Failover and backend health (Ai-router#17)

- **A role on several hosts.** `ClusterConfig` builds each role's model (planner, coder, brainiac,
  fast, and their streaming twins) over every Ollama backend configured with that role:
  `FailoverChatModel` / `FailoverStreamingChatModel` call the first healthy one and, when it can't
  be reached (`registry/Connectivity`: refused, unknown host, timeout), mark it unhealthy and try
  the next, each with its own model, `num_ctx` and options. A stream fails over only before its
  first piece. A failure of the request itself isn't retried elsewhere. With one backend per role
  (today) the bean is the plain model, so adding a second `backends[N]` with the same role (the
  commented cold fallback, say) is all a second host needs. The critics stay one backend each.
- **Health probes** (`registry/BackendHealthMonitor`, `backends.health.*` in
  `backends.properties`): every 30 s each Ollama node's `/api/ps` is read. A node that misses two
  probes in a row is marked unhealthy; an unhealthy one that answers is back at once (and the model index
  refreshed) instead of at the next 5-minute discovery. Dispatch failures still mark a backend at
  once.
- **Re-warming:** a node that answers but no longer has a backend's model loaded (Ollama or the
  machine restarted; the warmup keeps every model loaded with `keep_alive -1`) gets it warmed
  again (`ModelWarmupService.rewarm`), at most once per `rewarm-after` (10 min) per backend, and
  only for a model the node has.
- `GET /api/admin/health` adds `backends`: each one's health, what its node had loaded at the last
  probe, and its last failure.
- When every backend for a requested model fails, the fast model's answer ends with a note saying
  so (`RegistryDispatcher.downgradeNote`).

### Node gates (per-model queues, enhancement #9)

Every Ollama call goes through a gate (package `com.lantz.airouter.gate`; plan and measurements:
`documentation/Node_Queues_Plan.md`). `NodeGates` holds one `NodeGate` per `cluster.ollama.<id>`
node. A node runs at most `cluster.node.<id>.slots-per-model` requests per model; the rest wait in
line, best first: `interactive` > `vision` > `background`, then arrival. A free model's request
doesn't wait behind another model's line. The settings, in `cluster.properties`:
- `cluster.node.<id>.max-in-flight` (optional): a cap across a node's models.
- `cluster.node.<id>.max-wait` (PT10M; PT2M for `ultra128`): past it the caller gets
  `NodeBusyException` (503 on the pass-through).
- `cluster.gate.starvation-after` (PT5M): past it a waiting request counts as interactive.
- `cluster.gate.max-hold` (PT1H): a slot held this long is taken back with a warning.

Slots must match what each node runs. Defiant's llama-server takes `OLLAMA_NUM_PARALLEL=4`
(`deploy/com.lantz.ollama-env.plist`), so `ultra128=4`. The MLX runner on `ultra64` and `m2max`
takes one request per model whatever that variable says, so those are 1, as is `image`.

- **The router's own calls**: `NodeGates.acquire(url, model, priority)` returns a `Permit`, closed
  when the call and its stream end. Callers: `ProxyService` (vision passthrough at `vision`),
  `FastStreamService`, `NativeToolService`, `CompletionService` (at `background`) and
  `GenerateImageTool`. The agents' LangChain4j models get `GatedHttpClient`
  (`OllamaModelFactory`'s `httpClientBuilder`), which reads `model` from the body and frees a
  stream's slot on close or error. A URL that isn't a node's (cloud, `fm serve`) passes ungated.
- **The pass-through** `OllamaGatewayController`, `/ollama/<node>/api/*`, is Ollama-compatible.
  It forwards the body to the node and streams the response back unchanged, flushing each chunk.
  It runs inside the gate of the body's `model`, at the priority in the `X-Cluster-Priority`
  header (default `interactive`). `tags`, `ps`, `show` and `version` skip the gate. A full line
  gets 503 `{"error","node","model","waiting"}`. Only `chat`, `generate`, `embed`, `embeddings`, `tags`, `ps`,
  `show` and `version` are forwarded (403 for `pull`, `create`, `delete`, `copy`, `push`, `blobs`);
  a request whose `Origin` isn't the router's own (`cluster.router.url`) or listed in
  `cluster.gate.allowed-origins` is refused, since Ollama never sees the origin; bodies over 64 MB
  get 413 (Ai-router#11). `cluster.ollama.<id>.gateway-url` names each
  node's pass-through; git-agent's calls use it, at `background` (Ai-router#2 step 5).
- **Visibility**: `GET /api/gates` feeds the dashboard's Ollama cards
  (`dashboard.services[N].gate`). Prometheus (`/actuator/prometheus`) gets
  `router_chat_in_flight{node}`, `router_gate_active{node,model}`,
  `router_gate_waiting{node,model,priority}`, `router_gate_oldest_wait_seconds{node,model}` and
  `router_gate_wait_seconds_*{node,model,priority,outcome}` (outcome: ran / timeout / cancelled).
- Not gated: the startup warmup and `BackendRegistry`'s `/api/tags` discovery.
- **A request that gives up frees its slot** (Ai-router#19): the agents' streamed answers
  (`StreamAwait.forward`, the streaming brainiac) keep LangChain4j's `StreamingHandle` and cancel
  the stream when the request times out (`StreamAwait.MAX_WAIT`, 30 min), is interrupted (an SSE or
  NDJSON keepalive found the client gone) or its client is gone at the next piece; Ollama then stops
  generating and `GatedHttpClient` frees the slot at once, instead of after an answer nobody reads
  (`StreamCancelLiveTest`, run with `STREAM_CANCEL_URL`, showed the Ollama request ending within
  300 ms of the cancel). A request still waiting in the line leaves it when interrupted.

### Apple on-device model (`apple`, `apple-advanced`)

Apple's Foundation Model, served by `fm serve` (macOS 27.2+) as an OpenAI Chat Completions API on
each Mac that runs it — login agent `com.lantz.fm-serve`, installed with
`cluster-build/ops/fm-serve/install.sh` (README there). For short jobs that would otherwise take an
Ollama slot: Spock's titles and summaries, mealie-helper's recipe tags. `AppleRouteHandler` (a
`PassthroughRoute`, like vision) forwards the whole OpenAI body — system message,
`response_format` JSON schema, images — with `model: system` and `stream: false`, minus
`reasoning_effort` (refused for the on-device model). It picks the first healthy `role=apple`
backend the request fits: its text at 3.2 bytes a token (`fm count-tokens` on our docs) plus
`max_tokens` (or 512) for the reply, against `context-tokens`. So short jobs run on defiant (AFM 3
Core, 4K, loopback) and longer ones on shuttle (AFM 3 Core Advanced, 8K, LAN); `apple-advanced`
tries the larger context first. A failing backend is marked unhealthy and the next tried; a request
too long for every backend is refused with its size. `fm serve` also lists `pcc` (Private Cloud
Compute, Apple's servers): `models=system` keeps it out of the registry, so nothing leaves the LAN
this way. Text-only protocols (Ollama, Anthropic) reach it through `answer()` as one user message.

## API endpoints

| Path                   | Method | Format              | Client           |
|------------------------|--------|---------------------|------------------|
| `/v1/messages`         | POST   | Anthropic           | Claude Code (stream:true supported) |
| `/v1/messages/count_tokens` | POST | Anthropic        | Token-count endpoint (from `frontend-protocols`) |
| `/v1/chat/completions` | POST   | OpenAI              | Continue.dev, Spock, React apps |
| `/v1/models`           | GET    | OpenAI              | Model enumeration |
| `/v1beta/models/{model}:generateContent`       | POST | Gemini | Synchronous generation |
| `/v1beta/models/{model}:streamGenerateContent` | POST | Gemini | Streaming generation (SSE) |
| `/api/chat`            | POST   | Ollama              | OpenWebUI, Ollama CLI, Reins |
| `/v1/completions`      | POST   | OpenAI              | Code autocomplete (FIM `prompt` + `suffix`) — `CompletionService` |
| `/v1/embeddings`       | POST   | OpenAI              | Embeddings (float or base64) — `EmbeddingService` |
| `/api/generate`        | POST   | Ollama              | Ollama CLI text generation; with `suffix` or `raw: true` → autocomplete |
| `/api/embed`, `/api/embeddings` | POST | Ollama       | Embeddings (new and old Ollama shapes) |
| `/api/tags`            | GET    | Ollama              | Model list (OpenWebUI, Ollama CLI) |
| `/api/version`         | GET    | Ollama              | Version handshake |
| `/mcp`                 | POST   | MCP JSON-RPC 2.0    | Claude Code MCP tools |
| `/mcp`                 | GET    | —                   | Returns 405 (no server-initiated SSE stream) |
| `/mcp`                 | DELETE | —                   | Ends an MCP session |
| `/images/{filename}`   | GET    | PNG                 | Serve generated images |
| `/api/status`          | GET    | JSON                | Dashboard health proxy |
| `/api/versions`        | GET    | JSON                | Commit, dirty flag and build time of each service with a `dashboard.services[N].info` URL (its `/actuator/info`); shown on the dashboard cards |
| `/api/admin/refresh`   | POST   | JSON                | Force BackendRegistry model re-discovery |
| `/api/admin/health`    | GET    | JSON                | Per-backend health, loaded models, last failure — see "Failover and backend health" |
| `/api/code/search`     | GET    | JSON                | Code search (`q`, `repo`, `tests`, `limit`) — see "Code search" |
| `/api/code/status`     | GET    | JSON                | Code index state: last run, per-repo counts, last error |
| `/api/code/index`      | POST   | JSON (202)          | Queue a code re-index (the post-commit hook calls this) |
| `/memory`, `/api/memory/facts` | GET/POST/DELETE | HTML / JSON | Durable memory: remembered facts, this host and Spock's only — see "Durable memory" |
| `/v1/feedback`         | POST   | JSON                | A thumbs up/down (and note) on an answer, logged with its request's route and models — see "Feedback on answers" |
| `/v1/audio/speech`     | POST   | JSON → `audio/wav`  | OpenAI text to speech in a configured voice (Spock's 🔊) — see "Text to speech" |
| `/v1/audio/music`      | POST   | JSON → `audio/mpeg` | A song from a style prompt and lyrics (Music Maker) — see "Song generation" |
| `/v1/images/art`       | POST   | JSON → `image/png`  | A slide or a cover picture from a prompt (Music Maker), or a poster picture from a prompt and a photo (Poster Maker) — see "Picture generation" |
| `/api/jobs`            | GET    | JSON                | Scheduled jobs (`jobs.yaml`): next and last run, the file's problems — see "Scheduled jobs" |
| `/api/jobs/{name}/runs` | GET   | JSON                | A job's run history, newest first |
| `/api/jobs/{name}/run`, `/api/jobs/reload` | POST | JSON | Run a job now; read `jobs.yaml` again; this host only |
| `/api/jobs/briefing/run` | POST | JSON                | Build the briefing now (`send=true` mails it); this host only |
| `/api/jobs/briefing/latest` | GET | HTML               | The newest briefing |
| `/api/cloud/status`    | GET    | JSON                | Cloud gate: on/off, why blocked, today's spend and calls, escalation target, latest calls |
| `/ollama/{node}/api/*` | GET/POST | Ollama (pass-through) | One node's Ollama, inside its gate: body and NDJSON stream passed through; `X-Cluster-Priority` header; 503 when busy — see "Node gates" |
| `/api/gates`           | GET    | JSON                | Each node's gate: slots per model, in flight, each model's line (dashboard) |
| `/chat`, `/mealie`     | GET    | redirect            | To Spock / mealie-helper |
| `/evals/`              | GET    | HTML (static)       | The coding eval report, from `cluster.evals.report-dir` (`~/ai-env/evals/report`, written by `evals/run.py`; `config/EvalsWebConfig`) |
| `/`                    | GET    | HTML                | Cluster dashboard |
| `/actuator/health`     | GET    | Spring              | Health check     |

## Native tool calling

A request whose client offers its own tools (Claude Code, Continue.dev, OpenHands, any OpenAI or
Ollama agent) skips everything below: `ClusterService.answer` hands it to `NativeToolService`
first (unless it is a `STRUCTURED_OUTPUT` or `AUXILIARY` side request). That sends the client's
tools and full conversation (system prompt, tool calls, tool results) to a tool-capable Ollama
model over streaming `/api/chat` and returns the model's text and native `tool_calls`
(`ChatEvent.ToolCalls`); the client runs the tools and loops. No routing, memory, keyword tools or
router system message on this path. The model: a role alias the client names (`coder`, `planner`,
`brainiac`, `fast`, …), else a model an Ollama backend serves, else `cluster.tools.native.role`
(`brainiac` in `application.properties`; code default `code`). It sends that backend's `num_ctx`
(no model reload) and `truncate: false`. Overflow depends on Ollama's engine: the llama.cpp engine
(`qwen3-coder`) refuses with HTTP 400 `request (N tokens) exceeds the available context size (M
tokens)`, which becomes frontend-protocols' `PromptTooLongException` and so Anthropic's HTTP 400
`invalid_request_error` "prompt is too long: N tokens > M maximum" (Claude Code compacts on it);
other wording stays an `IllegalStateException` naming `num_ctx`. Ollama's own engine (`gpt-oss`,
`qwen3.5`) does not refuse: it answers, and the router logs a warning. Either way each answer
carries Ollama's `prompt_eval_count` as `ChatEvent.Done/ToolCalls.inputTokens`, which Anthropic
reports as `usage.input_tokens`, so Claude Code sees how full the window is and compacts in time
(launcher and thresholds: `cluster-build/ops/claude-local`,
`documentation/pending/Claude_Code_Frontend_Design.md`). Settings: `cluster.tools.native.{enabled,role,
think,num-predict}` in `application.properties`; `enabled=false` sends such requests through
routing and keyword tools like any other (every tool-offering client takes this path). One log line each way (`NativeTools →` / `←` with
tool-call names and prompt/output token counts).

Claude Code's own request (2.1.x) is ~35K tokens before any conversation — a ~28K-character system
prompt plus ~100K characters of tool definitions — so its first turn on the 27B coder takes ~4 min
of prompt processing (~130 tokens/s); later turns reuse Ollama's cached prefix and take seconds.
While it waits, frontend-protocols sends an Anthropic `ping` after every 15 s of silence
(`Streams.KEEPALIVE_MS`); without that Claude Code gave up on the silent stream after 3 minutes and
resent the request unstreamed.
The MLX runner does not enforce `num_ctx` (it reports a 262144 context), so this works at
`num_ctx` 32768 today. Its every request carries `output_config: {"effort": …}`; only
`output_config.format` marks structured output (frontend-protocols 3.2.0+).

## Feedback on answers (spock#12)

Every chat request is traced while it runs (`feedback/RequestTrace`, on the request's thread);
one whose body has `metadata.request_id` (Spock sends one, for the router's presets) is kept
afterwards. The trace holds the route
(`CategoryRouter`, the fast stream, native tools, structured output), the models that answered
(`TokenUsageMetrics`; the fast stream's own), the chunks retrieval gave the model
(`QdrantDirectRetriever`) and the keyword or MCP tool that ran (`KeywordToolDispatcher`). The
newest 2,000 traces stay in memory. `POST /v1/feedback` `{"request_id", "rating": "up"|"down",
"note"?}` (under `/v1` for Spock's CORS) appends one JSON line to `cluster.feedback.log-file`
(`~/ai-env/router/feedback.jsonl`) with the vote, the note (at most 2,000 characters) and the trace
(each model with its node), and counts `airouter_feedback_total{rating, route}`. A changed vote
is another line; the newest wins. An agent's model call that ends on another thread (a streamed
answer finishes on the HTTP client's thread; a failover attempt starts there) still reaches its
request: `TokenUsageMetrics.onRequest`, on the request's thread, ties the call's LangChain4j
invocation id to the request, and the answer's model is recorded by that id
(`RequestTrace.invocation` / `model(UUID, …)`; `FailoverStreamingChatModel` passes the id in each
attempt's options, since LangChain4j keeps it in a thread-local). A streamed answer's tool calls
and the model call after them also run on the HTTP client's thread, where LangChain4j does set that
thread-local (`CurrentInvocation`, internal API): a thread with no request of its own records into
the request its invocation is tied to, and `Spans` opens its spans (`tool.call`, `gate.wait`,
`model.call`) under the span current when the invocation started. The review route's second critic
runs under `RequestTrace.carrying` and `Spans.carrying`, so its model, node and spans belong to the
request (Ai-router#32).

## Metrics (Ai-router#1 phase D)

`/actuator/prometheus`, scraped by Prometheus on mini3 (cluster-build `ops/monitoring`, which adds
the `application` and `host` labels; plan: cluster-build `docs/Observability_Plan.md`). Package
`metrics`; meters on Micrometer's global registry (`RouterMeters`), like the older `airouter_*`
counters. Prometheus names: dots become underscores, counters end in `_total`, timers in
`_seconds_*`.

- **Chat** (`ChatMetrics`, around `ClusterService.chat`'s sink): `router_chat_requests_total` and
  `router_chat_duration_seconds` (histogram) by `route, model, node, protocol, client, stream,
  outcome` (ok / error / cancelled / refused); `router_chat_ttft_seconds` (first text or tool
  call); `router_chat_tokens_in_total` / `_out_total` and `router_chat_tokens_per_second`, from the
  answer's `Done` (Ollama's counts). Route, model and node are what `RequestTrace` saw on the
  request's thread (`NodeGates.acquire` records the node, `CloudGate` the cloud model and node
  `cloud`); a streamed agent answer and the second critic count too (Ai-router#32, see "Feedback on
answers"). The raw-HTTP paths (`FastStreamService`, `BackgroundChat`, `NativeToolService`) don't
go through LangChain4j's listeners and are unaffected.
  `client` comes from the User-Agent (`ClientTag`: claude-code, gemini-cli, java, ollama, python,
  curl, browser, other, none), held by a filter in an inheritable thread-local and carried into
  Spring's task executor by a `TaskDecorator`; a request with `metadata.request_id` is `spock`.
- **Tools and skills:** `router_tool_calls_total{tool, server, outcome}` and
  `router_tool_duration_seconds{tool, server}` (`ClusterMcpTools.dispatchToolCall`: keyword
  dispatch and `/mcp`; `LlmToolAdapter`: StrongAgent's tools); `router_skills_injected_total{skill}`.
- **Ollama** (`OllamaPsMetrics`, fed by `BackendHealthMonitor`'s `/api/ps` every 30 s):
  `ollama_model_loaded_bytes{node, model, num_ctx}`, `ollama_model_loads_total{node, model}` (a
  model appearing or its context length changing between probes, not counted on the first probe),
  `ollama_up{node}`. Nodes are named by their gate id, as in `router_chat_in_flight`.
- **RAG:** `router_rag_retrieval_duration_seconds{collection}`, `router_rag_chunks{collection}`,
  `router_rag_empty_total{collection}` (retrievals past the relevance gate that kept nothing; one
  the gate stops isn't counted), `router_rag_rerank_duration_seconds{collection}`,
  `router_codesearch_reindex_total{repo, outcome}`.
- **Cloud:** `router_cloud_calls_total{provider, model, outcome}` (ok / error / refused),
  `router_cloud_cost_usd_total{provider}`, `router_cloud_budget_remaining_usd` (NaN with no cap).

Histogram buckets are set for the timers in `application.properties` (`management.metrics.
distribution.*`).

### Traces (Ai-router#1 phase G)

Spans go to Tempo on the NAS (cluster-build `ops/monitoring/README.md`, "Logs and traces"):
build-logic adds Micrometer Tracing on OpenTelemetry to every app, and `cluster.properties` sets
the OTLP endpoint and samples every request. Spring's HTTP server span is each request's root
(`/actuator` requests aren't exported). The router's own spans (`metrics/Spans`, static like
`RouterMeters`; `MetricsConfig` hands it Spring's `Tracer`, `Tracer.NOOP` until then and in tests):

- `chat` (`ChatMetrics.run`): tags `protocol, stream, client, request_id` (Spock's
  `metadata.request_id`, so a Spock answer's trace can be searched), and at the end `route, model,
  node, outcome, tokens.in, tokens.out`; events `first text` / `first tool call`; the error.
- `gate.wait` (`NodeGates.acquire`: `node, model, priority`; failed on `NodeBusyException`) and
  `model.call` (from the slot until its permit closes, so a stream's whole length).
- `rag.retrieval` (`collection, hits, kept`) and `rag.rerank` (`collection, candidates`) in
  `QdrantDirectRetriever`; `tool.call` (`tool, server`) in `ClusterMcpTools.dispatchToolCall` and
  `LlmToolAdapter`.
- On the current span: `skill` (`SkillMatcher`), `cloud.provider`, `cloud.model`,
  `cloud.cost_usd` (`CloudGate.record`) and a `cloud refused: <provider>` event.

The task decorator carries the OpenTelemetry context into Spring's task executor with the client
tag, so a stream's spans stay under their request. Log lines carry `[traceId-spanId]` (Boot's
correlation pattern), which Alloy turns into Loki's `trace_id`.

## Text to speech (cluster-build#19)

`POST /v1/audio/speech` `{"input", "voice"?}` (`speech/SpeechController`, settings in
`tts.properties` as `tts.*`) speaks the input with the mlx-audio server on defiant's loopback
(`cluster.tts.url`, launchd agent `com.lantz.tts`, set up by `cluster-build/ops/tts/install.sh`).
The router adds the model (Qwen3-TTS Base) and the voice's reference clip and transcript
(`tts.voices.<name>.ref-audio`/`ref-text`); an unknown or missing voice gets `tts.default-voice`
(`spock`), so OpenAI clients' "alloy" works. `model` and `response_format` are ignored: the answer
is always WAV. 400 for no input or more than `tts.max-input-chars` (1500); 503 when
`cluster.tts.url` is blank or the server fails. Counts `airouter_tts_total{result}`. No node gate:
the server queues its own requests.

## Song generation

`POST /v1/audio/music` `{"prompt", "lyrics", "duration"?, "bpm"?, "format"?}`
(`music/MusicController`, settings in `music.properties` as `music.*`) answers the song's audio
(`audio/mpeg`; `format` wav or flac for those) once it is made, a minute or two later. `prompt` is
the style (genre, instruments, voice, mood), `lyrics` the words with `[Verse 1]`-style tags,
`duration` seconds (10 to `music.max-seconds`, default 60), `bpm` 30–300 or left to the model.
Music Maker is the caller. The song is made by ACE-Step 1.5 on the 64 GB Studio (`cluster.music.url`,
launchd agent `com.lantz.music`, set up by `cluster-build/ops/music/install.sh`) through its job API
(`music/MusicServer`: `/release_task`, `/query_result`, `/v1/audio`). 400 for a missing or too long
prompt or lyrics or an unknown format; 503 when `cluster.music.url` is blank, the server doesn't
answer `/health` within `music.ready-timeout`, or the job fails or outlasts `music.timeout`. Counts
`airouter_music_total{result}`.

ACE-Step's models take about 23 GB while a song is made, which doesn't fit beside both of that
Studio's chat models, so `music/MusicSwap` unloads the model of `music.swap-backend` (`ultra-code`)
before the first song (`keep_alive` 0, about 3 s) and tells `BackendHealthMonitor` to leave it
unloaded (`hold`). ACE-Step can't unload its models, so its wrapper on the Studio restarts it after
two idle minutes; `MusicSwap.release` (every `music.release-check-ms`) loads the chat model again
once no song is in flight and `/health` reports no models loaded or doesn't answer, or
`music.release-after` (10 min) after the last song regardless.

Since Ai-router#41 the swap goes through the node's gate (`registry/ModelSwap`, `NodeGate.reserve`):
- **Making room**: the first job reserves each model at the gate at `background` priority, which
  waits for the model's requests in flight (and those ahead of it in the line) to finish, then
  unloads it. Past the node's `max-wait` the job gets 503 (`result="busy"`) and nothing is unloaded.
- **While the models are out**: a request for one of them waits in the gate's line (the dashboard
  shows the model as "out for a song or picture"; `/api/gates` has `reserved`) and gets the gate's usual 503 after `max-wait`; it no longer loads
  the model beside the server's.
- **Requests before jobs**: while a request waits, a new job doesn't join a hold that has no job
  in flight, or one older than `music.max-hold` (15 min): it waits until the models have been back
  in use, so the waiting requests run first and the job then makes room again.
- **After a restart**: at startup (`ApplicationStartedEvent`, before the warmup) a server that
  still holds its models has the hold taken up again (`adopt`), so the warmup and the health
  probes leave the chat models unloaded until it is done. The hold itself is in memory only; the
  server's `/health` is what it is rebuilt from. The caller's request is still lost with the
  restart, and nothing cancels the job on the server.
The music server has no call to give its memory back early, so a waiting request waits for the
song and the wrapper's two idle minutes.

## Picture generation

`POST /v1/images/art` `{"kind", "prompt", "width"?, "height"?, "seed"?, "image"?}` (kind `poster` needs `image`, a photo as base64, and is 832x1216 by default) (`art/ArtController`,
settings in `art.properties` as `art.*`) answers the picture as `image/png` once it is made: under a
minute for a slide, five to six minutes for a cover, longer when other pictures are queued or a
model has to load. `kind` is `slide` (Z-Image Turbo, default 1280x720) or `cover` (Qwen-Image 2512,
default 1024x1024); `width` and `height` are multiples of 16 from 256 to 1536; without a `seed` the
router picks a random one. Music Maker is the caller. The picture is made by the art server on
the 64 GB Studio (`cluster.art.url`, launchd agent `com.lantz.art`, set up over ssh by
`cluster-build/ops/art/install.sh`) through its `POST /generate` (`art/ArtServer`); it keeps one
model in memory, makes one picture at a time and ends itself after five idle minutes to free the
memory. 400 for an unknown kind, a missing or too long prompt (`art.max-prompt-chars`, 2000) or a
size it can't make; 503 when `cluster.art.url` is blank, the server can't be reached, fails or
outlasts `art.timeout` (15 minutes). Counts `airouter_art_total{result}`. A picture takes no gate
slot (the server queues its own requests), but making room for it goes through the gate (below).

A slide's model takes about 21 GB and a cover's up to 49 GB at its end; beside the Studio's
planning (20 GB) and coding (17 GB) models that ended in up to 49 GB of swap (measured
2026-12-13, `cluster-build/ops/art/README.md`). So `art/ArtSwap` makes room while pictures are
painted, as `MusicSwap` does for songs (both are `registry/ModelSwap`): the first picture unloads
the default model of each backend in `art.swap-backends` (`ultra-plan`, `ultra-code`; the second
critic uses the planning model there, so it waits too). `ArtSwap.release` (every
`art.release-check-ms`) loads the backends' models again once no picture is in flight and the art
server holds no model (`/health`'s `loaded`), or `art.release-after` (10 minutes) after the last
picture. The coding model is also what songs unload: `BackendHealthMonitor` counts the holds, and
a swap's release leaves a model out that the other still holds (the gate counts the reservations
the same way). A plan, code or review request in between waits at the gate, and requests come
before pictures, as for songs above (`art.max-hold`); when a request waits and no picture is in
flight, `ArtSwap.release` asks the art server to give its memory back at once (`POST /unload`,
`ArtServer.unload`; a server without the call frees it after its five idle minutes).
`art.unload-url` and `art.unload-model` name one more model to unload (Flux, while the
art server shared defiant with it; blank now). Blank settings: nothing is unloaded.

## Structured output (Ai-router#14)

A request that asks for JSON — OpenAI `response_format` (`json_schema` → its schema,
`json_object` → `"json"`), Anthropic `output_config.format` (its `schema`, else `"json"`), Ollama
`format` — is answered by `StructuredOutputService` before routing (`ClusterService.answer`, after
native tool calling): one non-streamed Ollama call with that `format`, so the model's answer is
held to the schema, with the client's system text, its earlier turns and the prompt; no agent, no
session memory, no keyword tools. The model is the one the request names (a role alias, or a model
an Ollama node serves), else the fast model, at `interactive` in its node's gate; thinking off;
`max_tokens` (or `max_completion_tokens`, `options.num_predict`) up to 8192, default 2048. The
answer carries Ollama's token counts. Cloud aliases and models, and the pass-through routes (Apple,
vision, which forward `response_format` themselves), are left as before. Gemini's
`responseSchema` isn't read yet. Claude Code's own structured side requests (titles, summaries)
take this path too.

## Code autocomplete and embeddings

`CompletionService` (a `CompletionBackend`) answers `POST /v1/completions` and Ollama
`/api/generate` with a `suffix` (or `raw: true`): fill-in-the-middle on one model,
`cluster.completion.model` (`cluster.model.complete`, default `qwen3-coder:latest` — a 30B MoE
with ~3B active; ~0.1 s per completion warm) on `cluster.completion.url` (the ultra128 host),
whatever model the client names. The prompt is `cluster.completion.fim-template` (Qwen's
`<|fim_prefix|>{prefix}<|fim_suffix|>{suffix}<|fim_middle|>`) sent with `raw: true`, so it works
for models whose Ollama template lacks FIM (qwen3-coder reports no `insert` capability); a client
sending `raw: true` formats its own prompt. It sends `num_ctx` `cluster.num-ctx.complete` (8192),
`keep_alive` `cluster.completion.keep-alive` (30m — the first completion after an unload waits
~20 s), `cluster.completion.stop` plus the client's stops, and the client's `max_tokens` /
`temperature` or the `cluster.completion.{max-tokens,temperature}` defaults. An editor's cancel
closes the stream, which stops Ollama. `cluster.completion.enabled=false` removes the bean
(`/v1/completions` then answers 404; `/api/generate` always chats).

`EmbeddingService` (an `EmbeddingBackend`) answers `POST /v1/embeddings`, `/api/embed` and
`/api/embeddings` with the in-process `AllMiniLmL6V2EmbeddingModel` bean RAG uses (384-dim,
cosine — the same space as the `documents` collection), whatever model the client names; responses name
`all-minilm-l6-v2`. At most `cluster.embeddings.max-inputs` (512) inputs per request; a blank
input is a 400.

## Code search

Semantic search over the user's own repos (package `com.lantz.airouter.code`, settings
`cluster.code-search.*`; `enabled=false` removes every bean below).

- **Index** (`CodeIndexer`): each root in `roots` (default `~/git/ai`) is a git repo or a folder of
  repos (`CodeRepos`). Files come from `git ls-files --cached`: tracked files only, so changes to
  tracked files are searchable before commit but untracked scratch isn't (Ai-router#24); `exclude-dirs` (build output, `node_modules`, `golden`, …),
  files over `max-file-bytes` and binaries are skipped. Runs `initial-delay` after startup, then
  every `sweep-interval`, and on `POST /api/code/index` (cluster-build's post-commit hook); one at
  a time on the `code-indexer` thread. A file is re-embedded only when its content, its summary
  (a `ua` graph: the whole graph's version) or `CodeIndexer.CHUNKER_VERSION` changes (`doc_hash`); deleted files and
  repos are dropped. A changed file's new points are written before its old ones are deleted.
  A full first run of `~/git/ai` is ~5,400 chunks, ~20 s of embedding.
- **Chunks** (`CodeChunker`): Java is parsed with JavaParser — one chunk per method/constructor
  (Javadoc included, symbol `Type.method(ParamTypes)`) plus one `type` chunk per class/record/
  enum/interface with its fields (a field declared after the first method gets a `field` chunk);
  `.properties` files aren't indexed (they can hold secrets); Python, JS/TS, shell, Markdown, Gradle, YAML, HTML,
  CSS, SQL and TOML cut at their top-level definitions/headings, packed to 60 lines. Pieces over
  100 lines are split into 60-line windows (10 overlap). Unparseable Java falls back to lines.
- **Graph** (`CodeGraph`; `graph`, cluster-build#26): a chunk is embedded as `repo/path — symbol`,
  summary, code; results carry the file's layer and the files it uses, is used by and is tested by.
  - `local` (default, `LocalGraph`, no model): built from the files each index run reads (~250 ms
    for Ai-router). Summary: the first paragraph of the file's main doc comment (a Java type's
    Javadoc, a Python module docstring, a JS file's or script's leading comment), for every chunk
    of the file. Layer: the Java package below the repo's common prefix, else the directory. Uses:
    Java types named in the file (imports, then its package, then a unique simple name); relative
    JS imports; Python imports of repo modules. A test file's uses make it a test of them. Searches
    before the first run get no graph info.
  - `ua`: the `/understand` graph in `.ua/knowledge-graph.json` (Claude-written summaries, the
    smallest class/function summary overlapping a chunk, else the file's), re-read when it
    changes. `none`: no summaries or related files.
  Summaries are embedded, so changing `graph` needs another collection.
- **Embedder** (`CodeEmbedder`, cluster-build#26): `embedder.url` set (application.properties
  gives it `cluster.reranker.url`) embeds through the reranker service's `/embed`
  (`TeiEmbedder`: Qwen3-Embedding-0.6B, 1024 dims, the question after `embedder.query-prefix`,
  Qwen3's instruction); blank embeds with the router's MiniLM (`CodeSearchBeans`). Another model
  needs another collection.
- **Store** (`CodeIndexStore`): Qdrant collection `code_v3` (Qwen3's vectors with local-graph
  summaries, cosine, created on first run; the earlier `code_v2` has the same vectors with Claude's `.ua`
  summaries, `code_v1` the old MiniLM ones; keyword indexes on `repo`/`path`, bool index on
  `test`). Payload: `text_segment` (code), `repo`, `path`, `language`, `kind`, `symbol`,
  `start_line`, `end_line`, `test`, `summary`, `doc_hash`, `ingested_at`.
- **Keyword index** (`CodeKeywordIndex`, `keyword.enabled`): BM25 (k1 1.2, b 0.75) in memory over
  each chunk's `repo/path — symbol` and code, identifiers split into their words; rebuilt from the
  collection (`CodeIndexStore.chunks`) after an index run that changed something and after the
  first run, so a restart has no keyword lane until the first run (`initial-delay`).
- **Who may search** (`CodeSearchAccess`, Ai-router#24): the router's own host (loopback or one
  of its addresses: Claude Code, scripts) and Spock's host (`cluster.spock.url`). Anyone else
  gets 403 from `/api/code/search`, and a JSON-RPC error (code -32001) for an MCP `tools/call`
  of `search_code`. The MCP server runs tools off the request thread, so `CodeSearchMcpFilter`
  reads a `POST /mcp` body from another host, refuses that call (alone or in a batch) and passes
  everything else on unchanged. `/api/code/status` and `/index` stay open. The working tree only:
  no branch awareness, by decision.
- **Search** (`CodeSearchService`, cluster-build#26): two lanes, each fetching
  `rerank-candidates` (30): the vector search (the question's first 2,000 chars embedded; repo
  filter; test files out by default; `search.min-score` floor) and the keyword search, fused by
  reciprocal rank (k 60); the reranker then reorders the fused list's first 30 (the text it reads:
  symbol, summary, code). A hit's score is the reranker's, else its vector score (0 for a
  keyword-only hit). Then Markdown hits past the first `max-doc-hits` (2) move behind the rest
  (CLAUDE.md sentences matched word for word took #1 in half the searches; `-1`: no cap). The
  question can't be embedded: keyword lane alone; the reranker fails: the fused order. Step 1 measured the arms offline (`evals/experiments/code_search_embedders.py`);
  `evals/experiments/code_search_endtoend.py` runs the same questions through
  `/api/code/search` to compare the whole pipeline. Used by:
  - the **`search_code` MCP tool** (`SearchCodeTool`: `query`, optional `repo`,
    `include_tests`, `limit` ≤ 20; Markdown with location, summary, layer, related files, code);
  - `GET /api/code/search` (JSON hits);
  - **`CodeContextRetriever`** (`CodeSearchService.contextSearch`): the planner (after its
    documents) and coder agents get up to `context.max-results` (4) chunks, no test code, that
    clear a bar: the reranker's score ≥ `context.min-rerank-score` when it scored them, else the
    vector score ≥ `context.min-score` (a keyword-only hit never clears that one). So ordinary
    prompts get no code. A failed search adds nothing.
  - **Project scope** (2026-11-10): a chat request with OpenAI `metadata.project` (Spock sends the
    project's repo) is scoped to that repo while it runs (`ProjectScope`, keyed by session;
    `ClusterService.chat` sets and clears it). `CodeContextRetriever` reads the scope from the
    query's chat memory id (the session id, or `<session>:<suffix>`) and searches only that repo.

## Scheduled jobs (cluster-build#9)

Package `com.lantz.airouter.jobs`, settings `cluster.jobs.*` in `jobs.properties`. The jobs are
data: `~/ai-env/router/jobs.yaml` (`cluster.jobs.file`; the bundled `resources/jobs/jobs.yaml`,
whose header documents every key, is copied there when it is missing). `JobScheduler` reads it at
startup and on `POST /api/jobs/reload`, and runs each enabled job on its Spring cron on its own
two-thread scheduler (`JobsConfig`; not a bean, so Boot's `@Scheduled` scheduler is untouched).

- **Kinds:** `briefing` (the morning briefing below) and `prompt`: its `inputs` are fetched first
  (`http` a plain GET, e.g. a service's `/api/version` on this network, so not behind the URL
  guard: the owner writes its URL in `jobs.yaml`, no model does; `fetch` through
  `fetch_page`; `search` through `web_search`), each cut to 12,000 characters and fenced as data,
  then the prompt goes to `brainiac` or `fast` (`jobStrongModel` / `jobFastModel` in `ModelBeans`:
  the role's first backend at `background` priority in the node gates). The model may call only
  the `tools` the job names, and only tools that need no confirmation (`PromptJobRunner.check`;
  a job has no one to confirm, so its untrusted inputs never meet a write tool). `${...}` in the
  file is resolved from the router's settings.
- **Tied to an issue** (`issue: owner/repo#n`): each run first reads the issue's state from
  Forgejo (`IssueClient`, `cluster.jobs.forgejo-url`, git-agent's token file, so comments appear
  as git-agent). Closed: the job is **retired**, cut from `jobs.yaml` as text (its comments with
  it, every other line kept) into `jobs-retired.yaml` with the date and reason, and unscheduled, so
  a closed issue is never checked again. Unreachable: the run is `SKIPPED`. Open: after the run
  the job comments its answer (`comment: change`, the default, only when its `RESULT:` line
  differs from the last comment's; `always`; `never`) and a `RESULT` equal to `attention` adds
  `needs-you`. A job never closes its issue.
- **Runs:** one JSON line each in `cluster.jobs.dir/<job>.jsonl` (newest `keep`, 50): outcome
  (`OK`, `FAILED`, `SKIPPED`, `RETIRED`), the `RESULT:` value (else the first line), the answer,
  whether it commented. `jobs-state.json` there holds each job's last run and last commented
  result. `catch-up: true` runs a job once at startup when its time passed while the router was
  down (the briefing has it).
- **API and page:** `GET /api/jobs` (jobs, next and last run, the file's problems), `GET
  /api/jobs/{name}/runs`, `POST /api/jobs/{name}/run` and `POST /api/jobs/reload` (the router's
  own host only, `config/ThisHost`); the dashboard's "Scheduled Jobs" table, with "Run now".
- **Jobs today:** `briefing` (08:00) and `ollama-image-check` (Mondays 09:00, Ai-router#4: the two
  Ollamas' versions and Ollama's release notes; comments on #4 when the answer changes).
- YAML reads `off`, `no`, `yes` and `on` as booleans: quote such a name or value (`attention:
  "yes"`).

### The morning briefing (cluster-build#11)

Settings `cluster.briefing.*` in `jobs.properties`. The start of cluster-build#10's outbound
channel (email).

- **When:** the `briefing` job in `jobs.yaml` (08:00 America/New_York, after the daily feed
  fetches on mini3; `cluster.briefing.zone` is only the zone of the dates it shows).
  `POST /api/jobs/briefing/run?send=false|true` builds one outside the schedule, from the
  router's own host only; `GET /api/jobs/briefing/latest` shows the newest briefing.
- **What it reads** (`FeedItems`): the first chunk of every RSS item in `documents` published
  since the last briefing *sent* (`out-dir/briefing-last-sent.txt`; `first-lookback` 24 h
  before the first, never more than `max-lookback` 3 days), from ingest-watcher's per-item
  documents (`published_at`, `link`, Apple's `summary`).
- **Sorting** (`TopicClassifier`): `classify-model`, gpt-oss:120b on brainiac, at `background`
  in its gate, 40 items per call: lettered topics, numbered items, one `number: letter` line back
  (`-` for none), parsed strictly. Measured 2026-11-22 on 47 items: the 4B fast model put UK
  politics under US politics and made Science a catch-all; gpt-oss sorted them correctly, in 28 s.
  An item the model leaves unsorted (failure, omission) joins the topic of its closest
  description phrase at `fallback-min-score` (0.4, all-MiniLM on title and summary).
- **Stories** (`BriefingSelector`, no model): per topic, the same story from several sources is
  folded into one (title-and-summary embedding ≥ `same-story` 0.75, the same link or title), more
  sources first, then newest, at most `per-topic` 6.
- **Overview and more reading:** per topic, gpt-oss (`overview-with-classifier`; else the fast
  model) writes 2–3 sentences from the stories' titles and summaries, the items fenced as data
  (`BackgroundChat`, also used by the conversation summaries). `MoreReading` asks SearXNG for the
  lead story's title and keeps the first result from a site the topic's links aren't on, by name
  (`bbc.com` = `bbc.co.uk`).
- **The email** (`BriefingRenderer`): HTML with inline styles and a text part. Every title,
  summary and link comes from the feed items, escaped; only `http(s)` links. No model holds a
  tool or chooses an address.
- **Mail** (`Mailer`, Spring's `JavaMailSenderImpl`): settings read on each send from
  `mail-settings` (`~/ai-env/router/smtp.properties`: `host`, `port`, `username`,
  `password-file` (here `~/.config/mailer/email-token`, the iCloud app-specific password Forgejo's
  mailer uses) or `password`, `from`, `to`, `starttls`). Without the file the briefing is only
  saved. Only a briefing actually sent moves the "since" mark; nothing new sends nothing.
- **Saved:** each briefing as `out-dir/briefing-<time>.html` (`~/ai-env/router/jobs`, newest
  `keep` 14).
- **Live check without the router:** `BriefingLiveTest` builds one from the real Qdrant, models
  and SearXNG when `BRIEFING_LIVE_DIR` is set (mails it with `BRIEFING_LIVE_SEND=1`); run it with
  `./gradlew :ai-router:test --rerun --tests '*BriefingLiveTest'`.

## Cloud gate: privacy switch, budget, escalation

Every chat call that would leave the LAN goes through `cloud/CloudGate` (settings
`cluster.cloud.*` in `application.properties`): Groq, Gemini and Anthropic (`setCloudGate` wraps
each service's `CloudChatProvider` in a `GatedChatProvider`) and `ProxyService` (cloud-type
`backends[*]`, plus an Ollama backend or vision passthrough whose host is off the LAN, via
`CloudGate.guard`). A URL whose host resolves only to loopback, link-local, site-local or IPv6 ULA
addresses is never gated; one that doesn't resolve is treated as cloud. (`UrlGuard.isLocal`,
narrow on purpose: a doubtful range taken for local would let a call out uncounted. What may be
fetched for a model is the wider `GuardedFetcher.internal`.)

- **Privacy switch** — `cluster.cloud.enabled=false` (the default): nothing leaves the LAN. A
  refused call throws `CloudBlockedException` before any connection: the brainiac provider falls
  back to the local StrongAgent (one INFO line), verification uses Critic 1 instead of Groq
  (`GroqService.isBlocked()`), escalation is skipped, and the `groq`/`gemini`/`anthropic` aliases
  answer with the reason.
- **Budget** — `daily-budget-usd` (2.00; 0 = no cap) per local calendar day. Cost = tokens ×
  `prices[<model prefix>]` (USD per million, `"input,output"`; longest prefix wins; else
  `default-price`, deliberately high). Tokens come from the reply's `usage` (cloud-chat's
  `CloudChatResponse.inputTokens/outputTokens`; Ollama's `prompt_eval_count`/`eval_count`), or
  are estimated at 4 characters a token. A call's cost is known only after it returns, so the last
  call of a day can overshoot; the next is refused.
- **Log** — one INFO line and one JSON line per call in `log-file`
  (`~/ai-env/router/cloud-calls.jsonl`): time, provider, model, reason, tokens, estimated?, cost,
  ms, error. Never the prompt or answer. Read back at startup to restore today's spend and the
  latest 20 calls (`GET /api/cloud/status`). The reason comes from `CloudGate.because(reason, …)`:
  `requested` (a cloud alias), `brainiac-provider`, `verify` (Groq), `verification-flagged`,
  `registry-model` (`ProxyService.forward`), `vision`.
- **Escalation** — when the verifier flags a local StrongAgent answer, `StrongAnswerService` asks
  `escalate-to` (`anthropic` by default; `gemini`, `groq`, `none`) for a fresh answer to the
  prompt, without session history (the session already holds the turn). Non-streamed: it replaces
  the local answer (`AnswerVerifier.apply(…, escalate)`), and the correction pass runs only if the
  escalation is unavailable, fails or answers blank. Streamed: after the "Verification notes" the
  cloud answer is appended as "Second opinion from Claude". Needs the provider's key and the gate
  open. "Hard tasks" escalate by routing: `cluster.brainiac.provider` sends every brainiac answer
  to a cloud provider, and the aliases send one request.

`web_search` and `fetch_page` are not chat calls and are not gated (SearXNG on mini3 queries the
web on the router's behalf).

## Reasoning effort (gpt-oss)

gpt-oss can't turn reasoning off, but takes `think: "low" | "medium" | "high"` (Ai-router#5,
package `effort`). LangChain4j sends `think` only as a Boolean, so the agents' HTTP client
(`OllamaModelFactory.httpClientBuilder`) wraps the gated client in `ThinkEffortHttpClient`, which
sets a gpt-oss request's `think` to a level. A model is gpt-oss by the family its node reports
(`details.family` `gptoss`, read from `/api/tags` or once from `/api/show` at discovery,
`effort/ModelFamilies`; Ai-router#25), not by its name; a model not discovered yet falls back to
its name. The level is the request's own when the client names
one, else the backend's `backends[N].effort` (brainiac: `cluster.effort.brainiac`, `medium`).
`ClusterService.chat` reads the client's effort from the raw body (`ReasoningEffort.fromRequest`)
and holds it for the request's thread (`ReasoningEffort.during`):
- OpenAI `reasoning_effort` / `reasoning.effort`;
- Anthropic `output_config.effort` (Claude Code sends it on every request), or `thinking`
  (disabled → low; `budget_tokens` <4096 low, <16384 medium, else high);
- Gemini `thinkingConfig.thinkingLevel` / `thinkingBudget`;
- Ollama `think` (a level; `false` → low).

`none`/`minimal` map to low, `xhigh`/`max` to high. `NativeToolService` sends it the same way for a
gpt-oss tool call. Other models keep their Boolean. Work a request hands to another thread (the
review route's parallel critics) gets the role's level, not the client's. Thinking counts
against `num_predict` (STRONG: 4096), so a raised effort may need a larger cap.

## Routing logic

`ClusterService` implements frontend-protocols' `ChatBackend` SPI (see "One chat flow" under
Streaming). Its `dispatch()` is a thin facade over a multi-step strategy. `RouteResolver` resolves
each request once into a `RouteDecision` (alias, follow-up-aware routing/search text, MCP tool
match; the `auto` classification on demand) that every step reads — see "Routing classes" below.

**Step 0 — MCP tool detection.** Checked first across all protocols so tool invocations are
handled before any model routing. Every route runs the same single step
(`KeywordToolDispatcher.toolStep`): a pending confirmation, else the direct keyword match, else a
match with the previous user turn (skipped when the reply just cancelled a held tool, so it isn't
re-offered). A held tool runs on a bare "yes" ("ok", "go ahead", …); a bare "no" ("cancel", "never
mind", …) answers "OK, cancelled — I won't run '<tool>'." without a model; any other reply cancels it
and is handled as a fresh message; the result is narrated and recorded to memory. It runs once per
request (`RouteDecision.toolStepDone`): a failed tool is not retried by a later step or a failover
attempt. Scorer sessions (`:scorer` suffix) are excluded, and so is a registry model **proxied** to
its backend (a real model name on a cloud backend, or a non-primary model on an Ollama node): the
client asked for that model, so it answers without keyword tools. git-agent's tools match only when
the prompt has every word of the tool's name (`keyword-match=all` in `mcp.properties`, since
2026-11-10), so "plan a migration" reaches the planner and "a Spring Boot app" doesn't trigger
`create_app`.
Only the typed words are matched: fenced code blocks are left out first (`ToolMatchText`, used by
the direct, context, semantic and Claude Code tool matches), so an attached file's "Creates …" and
"app" don't trigger `create_app`.
A matched tool's arguments are filled by parameter name from the typed words
(`ToolCallSupport.fillByParameterName`): `ref` = the first `repo:branch[:path]` token (not
inside a URL or path, repo name with a letter), `description` = the text without it, `baseName` =
the word after "called"/"named", `name` (`enhance_app`) = the same or a `-api`/`-web`/`-mobile`
repo name, `port` = the number after "port", `type` = react / react-native|mobile / backend|api|server|spring,
`location` = the place asked about, any other first parameter = the whole prompt. A required one
that can't be filled is asked for (`MissingToolArgumentsException`).

**Step 1 — Short role aliases.** A static map (`RouteResolver.SHORT_ALIASES`) —
`planner`/`coder`/`critic`/`review`/`rag`/`documents`/`brainiac`/`fast`/`vision`/`apple`/
`apple-advanced`/`groq`/`gemini`/`anthropic`/`auto` — maps a model hint directly to a routing category (`groq`/`gemini`/`anthropic`
select that cloud provider directly). `auto` invokes the `PromptClassifier` to pick the route.

**Step 2 — Dynamic backend registry.** `BackendRegistry` holds the live set of models discovered
from all configured `backends[*]` nodes. A matching model routes to that backend's agent (Ollama)
or is forwarded via `ProxyService` (cloud/OpenAI/Anthropic/Gemini backends). Failover iterates the
ordered candidate list, marking failing backends unhealthy; image-only models fall back to chat
with a note.

**Step 3 — FastAgent / StrongAgent default.** Any unmatched hint (including Claude Code's own
`claude-*` self-identification) falls through here. When `cluster.routing.auto-upgrade=true`
(default), the `PromptClassifier` inspects the prompt and may upgrade to `StrongAgent` or another
specialist (code/plan/review/rag); otherwise FastAgent handles it.

Routing categories: `plan` → PlannerAgent, `code` → CoderAgent, `review` → Critic 1 + Critic 2 in
parallel, `rag` → RagAgent, `brainiac` → StrongAgent, `vision` → the vision backend, `apple` →
Apple's on-device model (`AppleRouteHandler`), anything else → FastAgent.

> **`StrongAgent` is wired to `strongModel`** (the `role=brainiac` backend). Chain-of-thought
> reasoning is enabled. Uncertain claims are self-qualified in the response, and a verification
> pass (`AnswerVerifier`: Groq when enabled, otherwise Critic 1 on a one-shot memory id) runs
> after each local StrongAgent answer (`cluster.routing.verify-strong`, default `true`). The pass
> is skipped when the answer is grounded in retrieved chunks or a successful tool result
> (`StrongAgent.chat` returns a `Result` with `sources()` and `toolExecutions()`): the verifier
> sees only the question and the answer, so it can't check those. `cluster.brainiac.provider`
> (`local` in `application.properties`) selects a cloud provider instead — see "Key dependency
> notes".

`auto` is the recommended OpenWebUI/default model — it lets the `PromptClassifier` choose the route
rather than always using FastAgent.

**Semantic router** (`classifier/SemanticRouter`, `cluster.routing.classifier=semantic` — the
default; `keyword` restores the substring rules alone). Route examples in
`src/main/resources/routing/routes.tsv` (fast, probe, rag, brainiac, plan, code, review and
`tool:<name>` routes, 20–40 each) are embedded once at startup with AllMiniLmL6V2; a prompt's last
512 chars are embedded (~2 ms; the last, so a follow-up joined to its previous question keeps the new prompt) and scored per route as the mean cosine of its top-5 examples. The
leader wins at score ≥ 0.20 and margin ≥ 0.08 (`cluster.routing.semantic.*`, picked by
leave-one-out over the examples, not the eval); a fast/probe/rag near-tie goes to `probe` (the
RagProbe arbitrates); a keyword no-signal default yields to the semantic leader; otherwise the
`PromptClassifier` decision stands. Tools: a tool route must pass a stricter bar (score ≥ 0.30,
margin ≥ 0.15, `tool-min-score`/`tool-margin`) to set the tool; a confident non-tool route drops a
keyword match (and skips the context match); otherwise the keyword match stands. `routes.tsv` ends
with confusable negatives (unit conversions, time zones, climate explanations, "what does X
mean"). One INFO line per decision (`SemanticRouter: … route= score= margin= runnerUp= …`).
`RoutingEvalTest` runs both classifiers through `RouteResolver` over
`src/test/resources/routing/eval.tsv` and `eval-holdout.tsv` (incl. tool traps), reported
separately (RagProbe stand-in: rag rows hit). Keep `routes.tsv` and the eval rows disjoint.

**Factual questions → RAG probe.** A plain factual question ("what does IDIC stand for?") can't be
sorted by wording alone — it may be about the knowledge base or general knowledge. The classifier
returns `probe` for short questions (under 30 chars, ending in `?` or starting with a question word,
not an image ask) and for longer questions that match no stronger signal and either contain "what
is / who was / when did / how do I…" or start with what/who/when/where/which/how/define. Long
"why…" and "explain…" prompts still go to brainiac. `RouteResolver.classified` then asks `RagProbe`
(`com.lantz.airouter.rag`): one top-1 Qdrant search on `documents`, no reranker, about a second.
A best chunk at or above `cluster.routing.rag-probe-min-score` (0.60) routes to `rag`, anything
else (or a Qdrant error) to `fast`; `0` disables the probe.

**News questions → recent items first** (Ai-router#31). Under `auto`, a prompt whose keyword
tool is `web_search` and whose words name the news or a recent time (`classifier/RecentWindow`:
today/tonight/breaking 2 days, yesterday/last night 3, this month 31, this week/latest/recent/news/
headlines 8, so last week's roundup published a day late still counts; "current", "right now" name none) is probed first, limited to chunks published in
that window (`RagProbe.hasRecentDocuments`: rag-common's `topScore(text, publishedSince)` on the
`published_at` datetime index). A best chunk at or above `cluster.routing.recent-probe-min-score`
(0.60; the newest Java roundup alone scored 0.6497, unrelated news questions 0.54 at most) drops the web search: the decision is `rag` (`RouteDecision.recentNews`) and carries
`publishedSince`, which `searchParams` passes as `FollowUp.PUBLISHED_SINCE`, so
`QdrantDirectRetriever` searches only those chunks. A miss, a prompt that asks for the web outright
(`WebSearchTool.asksForTheWeb`), another alias or no probe keeps the web search. If nothing
survives the reranker, StrongAgent answers with its own `web_search` as for any empty RAG search.
Dated chunks are RSS items and, since ingest-watcher's `DocumentParser.pageHeader`, HTML pages
that state their publish date (InfoQ, Baeldung).

**Asking what a source says → RAG directly.** "What does Baeldung say about JPA?", "how does
Memory Alpha describe the Borg?" and similar (`what/how do/does/did … say / write / describe /
explain / recommend / cover`) are a `rag` signal, alongside "according to" and "based on the
document". The knowledge base is searched with just the topic (`PromptClassifier.sourceTopic`,
passed as `searchText`), since the full question can sit far from the stored wording. When nothing
survives the reranker, `ragRetriever` hands RagAgent the line "No document in the knowledge base
matched this question." (`RagBeans.NO_MATCHING_DOCUMENTS`) so it says so instead of answering
from memory.

### Routing classes (`com.lantz.airouter.service`)

| Class | Responsibility |
|---|---|
| `ClusterService` | `ChatBackend` implementation: the one `chat()` flow for every protocol (history, client tools, memory commands, structured output, the streaming choices) |
| `ChatRouting` | the routing facade split out of `ClusterService` (Ai-router#25): `dispatch` by model hint, `routeByCategory` / `streamByCategory`, the model lookups (`fastStreamModel`, `isKnownModel`, specialist and streaming category, `findMcpTool`) |
| `FastStreamService` | the live fast stream: direct streaming `/api/chat` to the fast node (system message, trimmed history, `think:false`, `num_ctx`, `num_predict`); a gone client closes the body so Ollama stops |
| `SpecialistCoalescer` | duplicate parallel Claude Code specialist requests answered once (session + category, 3 s window): `stream` — the first request streams, a duplicate gets the whole answer as one piece |
| `ToolCallSupport` | tool arguments from free text (locations, paths, code, image URLs, the image-edit marker), image-edit follow-ups, narration prompts |
| `RouteResolver` / `RouteDecision` | `SHORT_ALIASES`; one decision per request (routing + search text, tool match, pending-confirmation flag; `auto` classification + RAG probe via `classified()`) |
| `KeywordToolDispatcher` | tool detection (direct + context), arguments, confirmation gate (`PendingToolCallStore`), execution + narration |
| `CategoryRouter` + `RouteHandler`s | category → handler (`Plan`/`Code`/`Review`/`Rag`/`Fast`/`Strong`/`Vision`/`Apple`/`Cloud`×3), tool step, timing logs, the default fast/auto-upgrade route |
| `PassthroughRoute` | routes that take a whole OpenAI body (`VisionRouteHandler`, `AppleRouteHandler`); `ClusterService.passthrough` asks each |
| `RegistryDispatcher` | registry models: agent vs proxy, failover, unhealthy marking, image-only note |
| `StrongAnswerService` / `AnswerVerifier` | brainiac provider switch, local StrongAgent (+ streaming), grounding; verify/correct pass |
| `ConversationMemoryService` | client history, recorded tool exchanges, `FollowUp` routing/search text, one-shot verifier memory |

A streaming `chat()` calls `resolveStreamingCategory` and then `streamByCategory` /
`routeByCategory` for one request. A classified `auto` decision made with a session id is
remembered under (session, prompt) for 30 s and taken by that second call, so neither the
classifier nor memory is read twice; a session's entries are dropped when `useClientHistory`
changes its memory. Every protocol resolves with its session.

## Streaming

### One chat flow

frontend-protocols decodes each request into a `ChatRequest` and calls `ClusterService.chat`
(the `ChatBackend` SPI), which runs the same steps for every protocol; the library only encodes
the `ChatEvent`s back (`Text`, `Progress`, `ToolUse`, `Error`, `Done`).

1. Session: a side request (`AUXILIARY`: the Gemini scorer, or Claude Code's unstreamed background
   jobs such as its progress summary) runs on the `:scorer` twin of its session, so it stays out of
   the conversation's memory and off keyword tools (a progress summary must never match
   `web_search`).
2. History: an authoritative client history (OpenAI and Ollama clients resend the conversation)
   replaces the session's memory via `useClientHistory`.
3. An image-edit follow-up in the client history gets the `[[EDIT_IMAGE_URL:…]]` marker
   (`ToolCallSupport.withImageEdit`).
4. Non-streaming → `dispatch`, one piece, then `Done` with the tokens its agent model calls
   reported on the request's thread (`config/RequestTokens`, fed by `TokenUsageMetrics`; Ollama's
   `prompt_eval_count`/`eval_count`), which frontend-protocols reports as the reply's `usage`
   (OpenAI, Anthropic) or `prompt_eval_count`/`eval_count` (Ollama). A call on another thread (the
   second critic) isn't counted; with no agent call, the counts stay 0.
5. Streaming: the specialist category (`STRUCTURED_OUTPUT` skips classification) →
   `streamByCategory` (Claude Code: through `SpecialistCoalescer.stream`, so the first of a
   duplicate pair streams);
   else a known model off the fast node → `dispatch`; else, for Ollama only,
   `ollama.fallback-category`; else a keyword/context tool or a pending confirmation → the `fast`
   route (tool step); else the live fast stream (`FastStreamService`) with the client history,
   the requested fast-node model, and `Done(tokens)`.

Tool progress (`ProgressContext`) is bound to the sink for every streaming request: Ollama shows
it as text, OpenAI as an SSE comment, Anthropic as `ping`. Errors use each protocol's error shape
(frontend-protocols' `ProtocolErrorAdvice`; in-band once a stream has started).

`AnthropicController` and `OpenAiController` detect `"stream": true` and return
`text/event-stream` (SSE) responses.

**FastAgent path:** Proxies Ollama `/api/chat` stream in real time — tokens appear as they
are generated.

**Streaming `auto` is classified too.** Every streaming chat calls
`resolveStreamingCategory(model, prompt, session)`; for `auto`, `ClusterService` runs the
classifier and RAG probe. A `fast` result streams live; a specialist result streams where that
specialist supports it (rag, plan, code, review, local brainiac — below) and otherwise arrives as
one chunk. Anthropic
structured-output meta-requests (`output_config`, e.g. title generation) skip classification and
stay on the fast path.

**Streaming runs MCP tools on the fast route.** The live fast stream calls Ollama directly and
skips tool detection, so `chat()` checks the `RouteDecision` (direct or context tool match, or a
pending-confirmation reply) first. On a match it sends the request through
`streamByCategory("fast", …)` instead, whose tool step runs the tool and returns the narrated
answer as one piece.

**Ollama-format clients (`/api/chat`, `stream: true`):** specialist aliases run as above. `fast`,
`auto` classified as fast, or a model served on the fast node stream live from the fast model
(`ClusterService.fastStreamModel`). Any other model the registry knows streams too (Ai-router#20,
`RegistryDispatcher.stream`; any protocol): a role's own model through its category's stream, a
model proxied to an Ollama node straight from that node (`FastStreamService.streamFrom`, with the
router's system message and the client's history, `num_ctx` only for the node's primary model, as
the non-streamed proxy sends), a cloud model in one piece. Failover works until the first piece
has reached the client. Only an unrecognised model name — a client that can't choose one, e.g.
Reins — gets `ollama.fallback-category` (currently `brainiac`), which streams as brainiac does.

**RAG streams progressively** (all three formats). Specialist routes go through
`ClusterService.streamByCategory(category, sid, prompt, onText)`. `ClusterService` streams `rag`
from `RagAgent.answerStream` (a `TokenStream` on `fastStreamingModel`, the streaming twin of
`fastModel`), so the answer starts as soon as retrieval and reranking finish (~0.5–1 s). A prompt
answered by an MCP tool or a pending confirmation still arrives as one piece. Since 2026-11-10 the
Anthropic path streams too: `SpecialistCoalescer.stream` lets the first of Claude Code's duplicate
requests stream and hands a duplicate the whole answer, so session memory still gets one turn.

**Brainiac streams too** (local provider). `StrongAgent.chatStream` (on
`strongStreamingModel`, the streaming twin of `strongModel`) sends text as the model writes it;
its tool calls (web search, page fetch) run before the text starts. Verification can only judge a
finished answer, so on this path it runs afterwards: an answer grounded in retrieved chunks or a
successful tool call skips it, and otherwise any claims the verifier flags are appended as a
"Verification notes" section rather than rewritten. A cloud brainiac provider
(Groq/Gemini/Anthropic) still arrives as one piece.

**Planner, coder and critics stream too** (2026-11-10). `code` forwards `CoderAgent.code`'s
`TokenStream`; `plan` uses `PlannerAgent.planStream` on `plannerStreamingModel` (the streaming twin
of `plannerModel`); `review` sends Critic 1's heading and report as it is written while Critic 2
runs in parallel, then Critic 2's whole section — the same text as the non-streamed answer. All use
`StreamAwait.forward`. Routes that still arrive as one piece (fast through FastAgent after a tool
step, vision, the cloud aliases and cloud registry models, a cloud brainiac) are wrapped as a single SSE/NDJSON payload with correct stop
events; the SSE keepalive (frontend-protocols) covers the silence before it.

**Tool narration:** `needsNarration = true` only for `get_weather_forecast` (structured
markdown report, loaded externally from the bundled `mcpsample` server;
`ToolConfig.NARRATION_TOOLS_LIST`); internal router tools default to `false`
(`RouterTool.needsNarration()`). Claude Code and other tool-offering clients run tools themselves
(native tool calling, above).

On the keyword-dispatch path every client without its own tools hits (OpenAI/Ollama/Gemini, and `rag`/`auto` before RAG runs),
`KeywordToolDispatcher.executeMcpTool` narrates every non-image tool result through FastAgent with
`ToolCallSupport.narrationPrompt(question, toolText)`. It passes the user's question and tells the model to lead with the answer.
`web_search` matches only explicit search intent, the news, a whole-word recency word (current,
latest, recent, today, last night, this week…), real-time topics and "who is the new/next…"; a
plain "who is X?" or "what happened at Y?" is left to the classifier and RAG probe.
`generate_image` matches its verbs and nouns as whole words.

**Claude Code `<system-reminder>` stripping:** Claude Code injects its own meta-content
(`<system-reminder>` blocks, `<session>` wrappers) into every user message. The Anthropic
protocol layer (`AnthropicService`/`AnthropicUtils.stripSystemReminders()` in
`com.lantz:frontend-protocols`) removes these before the prompt reaches any model to prevent
20 KB+ prompt bloat.

## Tools

### MCP tools (via `com.lantz:mcpserver`)

The MCP server is provided by the **`com.lantz:mcpserver`** library (see `../mcpserver`), built on
the official MCP Java SDK (`io.modelcontextprotocol.sdk`); `mcp.server.http=true` in
`mcp.properties` serves Streamable HTTP on `/mcp`. `ClusterMcpTools` implements `McpToolProvider`
with the internal cluster tools plus any tools discovered from external MCP servers
(`com.lantz.mcpclient.ExternalMcpRegistry`) and plugins. It advertises `mcpServerName()` →
`"private-cluster"` (from `mcp.server.name`) so the MCP `initialize` handshake presents a
meaningful identity to Claude Code and other MCP clients. **Late MCP servers:** when a server that was unreachable at startup
connects (git-agent after a network outage), `tools/McpToolRefresher` hears it from
`ExternalMcpRegistry`, calls `ClusterMcpTools.refresh()` (keyword dispatch sees the tools) and
`McpService.refreshTools()` (`/mcp` lists and serves them). **Changed tools** (Ai-router#7, 2026-11-21): the registry's health check (every
`mcp.http.health-check-interval-seconds`, 30) also lists a connected server's tools again and
replaces them when they differ, so a git-agent deploy that adds a tool reaches `/mcp` within about
30 s (git-agent's restart keeps the router's session through session recovery, so it never looked
like a reconnect). Agents built at startup keep their LLM tools.

Internal tools are `RouterTool` beans in `com.lantz.airouter.tools`, one class per tool, converted
to `ClusterToolDefinition`s. Each declares a `ToolMode`: `MCP` (exposed over `/mcp` and keyword
dispatch), `LLM` (callable by StrongAgent through LangChain4j tool-use, via `LlmToolAdapter`), or
`BOTH`.

| Tool | Mode | Input | Pipeline |
|------|------|-------|----------|
| `generate_image` | MCP | `prompt` | SCS enhancement → Ollama `/api/generate` on the image node → saves PNG → returns URL + inline base64; a reference/edit image URL on this network is refused unless it is the router's own `/images/` or a `fetch-page.allowed-urls` prefix (fetched like `fetch_page`, no redirect followed) |
| `web_search` | BOTH | `query` | SearXNG (`searxng.url`) → top-5 results as Markdown |
| `fetch_page` | BOTH | `url` | Fetches a web page and returns its main readable text; refuses addresses on this network (loopback, 10/8, 172.16/12, 192.168/16, link-local, IPv6 ULA, carrier NAT 100.64/10, reserved IPv4, and IPv6 that carries an IPv4 address: NAT64, 6to4, Teredo), checking every redirect hop (5 at most, 8 MB), unless the URL starts with a `fetch-page.allowed-urls` prefix (Ai-router#10). The fetch is app-commons' `GuardedFetcher` (`utils/UrlGuard.fetcher`): the check is the HTTP client's own name lookup, so the address checked is the one connected to and DNS rebinding has no second lookup (Ai-router#42) |
| `search_code` | MCP | `query` (+ `repo`, `include_tests`, `limit`) | Code search over `~/git/ai` (`code_v3`) — see "Code search" |

When any Agent Skills are bundled, an `activate_skill` tool (input `skill_name`) is also
registered — it returns the named skill's full instructions. `get_weather_forecast` is loaded
externally from the bundled `mcpsample` server, not defined here. The code-review and planning
pipelines (`deep_code_review`, `review_file`, `generate_with_plan`, …) are git-agent's MCP tools,
connected through `mcp.http.servers[0]` (`cluster.git-agent.url`, `enabled=true` in
`mcp.properties` since 2026-11-10; git-agent uses the user's own SSH identity). `ToolCallSupport` still extracts arguments for those names.

**`web_search` vs weather:** `WebSearchTool.isWebSearchRequest` intentionally does **not**
match weather/forecast prompts. Because `web_search` precedes the external
`get_weather_forecast` in the tool list, matching "weather"/"forecast" there would shadow the
dedicated weather tool, so those prompts fall through to `get_weather_forecast`.

### Image prompt enhancement

Before sending to the image model, `GenerateImageTool.generateImage()` calls the fast model
(thinking disabled) with a Subject-Context-Style (SCS) system prompt to enrich the bare user
description into a detailed single-paragraph prompt covering subject, context, and style. This
adds several seconds, small against Flux's generation time; lower `cluster.image.width/height` if
images get slow (`0` = the model's default size).

**Flux runs on its own image-only Ollama 0.32.5 instance** (`cluster.ollama.image.url`, port
11435 on defiant, with its own models directory), because Ollama 0.32.6+ removed image generation
(`image generation models are not currently supported`). Install steps and stop/start commands are
in `deploy/com.lantz.ollama-image.plist`; restart with `deploy/restart-ollama-image.sh`. When a
current Ollama supports image models again, move Flux to the main instance and retire this one.

Controlled by `image.properties`:
```properties
# true  — enrich prompt via the fast model before sending to Flux (default)
# false — send the raw user prompt directly (useful for A/B testing or pre-detailed prompts)
cluster.image.enhance-prompt=true
```

The log shows before/after on every generation:
```
INFO  GenerateImageTool.generateImage: enhancing prompt — original='a sunset over the ocean'
INFO  GenerateImageTool.generateImage: enhanced prompt — result='A blazing sun descends toward...'
INFO  GenerateImageTool.generateImage: sending to model='x/flux2-klein:4b' (enhanced)
```

### Image serving

Generated images are saved to the image directory (`image.dir`, `~/ai-env/router/images/`, configurable
via `image.dir`) on the router machine and served at:
```
GET http://<router-host>:8080/images/{uuid}.png
```
`GenerateImageTool` returns the HTTP URL (built from `router.base-url`, which `image.properties` sets to `cluster.router.url`; no host is built in since Ai-router#25) in its result string.
`ImageController` serves the files and evicts those older than `image.eviction-days` (default 14)
on a once-daily background scan — kept long (days, not minutes) since an image referenced by a
conversation's `edit_image_url` needs to still be fetchable well after the session that generated
it.

### Claude Code MCP configuration

MCP server config lives in **`~/.claude.json`** (not `~/.claude/settings.json`):
```json
{
  "mcpServers": {
    "private-cluster": {
      "type": "http",
      "url": "http://defiant.blantz.net:8080/mcp",
      "timeout": 600000
    }
  }
}
```
`timeout` is in milliseconds — image generation can take minutes. Set to 600 000 (10 min).

### How MCP tool invocation works

Claude Code's MCP tool calls require a two-layer protocol:

1. Claude Code includes the tool definitions in every `/v1/messages` request
2. The AI model responds with a `tool_use` content block naming the tool
3. Claude Code calls `POST /mcp tools/call` with the tool name and arguments
4. Claude Code sends the `tool_result` back to `/v1/messages`

When Claude Code is connected to the router, step 2 can't come from the local agents (the local agents return no Anthropic-format `tool_use` blocks). The router compensates by
detecting tool requests via the keyword-matching predicates each tool registers (e.g.
`GenerateImageTool::isImageRequest`, `WebSearchTool::isWebSearchRequest`) through
`McpToolProvider.findMcpTool()` (mcpserver; `ClusterMcpTools` is the provider), then emitting synthetic `tool_use` SSE blocks so Claude Code still
calls `/mcp` correctly.

## Agent Skills

**Skills live in two places — change both.** git-agent calls Ollama directly, so nothing below
reaches its prompts; it attaches skills per tool (`git-agent.tool-skills`, `SkillLibrary`). A skill
git-agent uses is a copy: `Ai-router/src/main/resources/skills/<name>/SKILL.md` (router chat) and
`git-agent/src/main/resources/skills/<name>/SKILL.md` (git-agent tool prompts). A change in one
location must be made in the other in the same change (`diff -r` the two `skills/<name>` folders to
check). Today: `increase-code-coverage`, copied from `~/.claude/skills/increase-code-coverage`.

Agent Skills (Anthropic's Agent-Skills format) are bundled under
`src/main/resources/skills/<name>/SKILL.md` — YAML front matter (`name`/`description`) plus an
instruction body. Sibling files load as bundled resources (a `scripts/` subdirectory is
excluded); `src/main/resources/skills/README.md` documents the format and is itself ignored
(no `SKILL.md`).

`SkillRegistry` (`com.lantz.airouter.skills`, a `@Component`) loads the skills at startup via
`ClassPathSkillLoader` and wires them into two places:

- **Local chat — `SkillMatcher` (match and inject, since 2026-11-10).** The local agents can't call
  tools, so the router activates skills for them. A skill matches when the prompt names it
  (`/name` or the bare name as a word) or when MiniLM cosine similarity between the prompt and the
  skill's `name: description` is ≥ `skills.inject.min-score` (0.5). The best
  `skills.inject.max-skills` (1) are appended **after** the prompt as `<skill name="…">` blocks,
  each capped at `skills.inject.max-chars` (8000). After, not before: the agents' retrievers embed
  the whole message and MiniLM reads only its first ~256 tokens. `CategoryRouter.withSkills` applies
  it to every handler (`answer` and `stream`, after the keyword-tool step, which sees the bare
  prompt) and `ClusterService` to the direct fast stream. Not applied to native tool calling
  (agent clients bring their own context). The augmented prompt is what the agents' chat memory
  stores. Settings in `tools.properties`; `skills.inject.enabled=false` turns it off. Logs
  `Skills: injecting [name (score)]`.
- `ClusterMcpTools` registers an `activate_skill` tool (only when at least one skill is present)
  that returns a named skill's full instructions on demand — for MCP clients such as Claude Code.

The system prompt doesn't list the skills (local models can't call `activate_skill`). When no skills are present the feature is fully dormant (no
matching, no `activate_skill` tool). **Bundled today:** `increase-code-coverage` (copied 2026-11-13 from
`~/.claude/skills/increase-code-coverage`; ~7.6k characters, under the 8,000 cap). Tests that need an
empty registry use a base path with no skills (`NO_SKILLS`), not `skills`.

`SkillRegistry` also merges in skills contributed by plugins (`src/main/resources/plugins/<name>/SKILL.md`)
— see the **Plugins** section below for the full picture of how skills, plugins, and
`mcp.properties` relate.

The `com.lantz.airouter.skills.override` package (`Skill`, `SkillResource`, `Skills`,
`ClassPathSkillLoader`) is a **permanent, intentional divergence** from `dev.langchain4j.skills.*`,
not a stand-in awaiting a swap. The official `langchain4j-skills` module exists in the BOM, with
matching type names, but it is not behavior-compatible (verified against the fat-jar packaging
and the `SkillRegistryTest` fixtures):

- `ClassPathSkillLoader.loadSkills(String)` throws `IllegalArgumentException("name cannot be null
  or blank")` for a `SKILL.md` with no YAML front matter (no directory-name fallback), and aborts
  the *entire* batch rather than skipping just that skill. This codebase's `skills-fixtures/
  no-frontmatter/SKILL.md` fixture — a deliberately supported, tested case — reproduces this
  exactly.
- `Skills.from(...)` throws `IllegalArgumentException("skills cannot be null or empty")` on an
  empty list, but "zero skills bundled" is Ai-router's default state (`src/main/resources/skills/`
  ships with no `SKILL.md` by default) and `SkillRegistry.isEmpty()` must return `true`, not throw.
- The official `Skills` is a `ToolProvider` factory for `AiServices.builder().toolProviders(...)`
  wiring, a different integration model than the hand-rolled MCP `activate_skill` tool this app
  uses (see the "Caveat" below) — it has no `find(name)`/`isEmpty()` surface to swap in for.

See `SkillRegistry`'s own javadoc for the full detail. Re-check these three gaps against whatever
LangChain4j version is current before ever attempting this swap again.

Activation design and the options considered: `documentation/Skills_Activation_Design.md`.

## Plugins

A plugin bundles, under one name, an optional skill and an optional MCP tool connection. Plugins
are **static and startup-only** — configure, restart, done. No hot reload, no admin endpoints, no
marketplace.

**Why plugins are a third mechanism, not a merge of Skills and `mcp.properties`.** MCP
client/server support lives in the separate `mcpclient`/`mcpserver` repos because it's a
cross-process protocol — different services (Ai-router, git-agent, mcpsample) actually talk MCP to
each other over the network. Skills are pure in-process context (a markdown file injected into
this process's own system prompt); nothing else consumes them, so there was never a reason to
extract them into a library. Plugins sit alongside both, as a bundling/naming layer — they don't
replace `mcp.http.servers[*]` (still the right tool for a quick one-off external MCP connection)
or the built-in `skills/` directory (unchanged).

**Configuration — three files, three independent concerns:**

- **`tools.properties`** (`com.lantz.airouter.plugins.PluginProperties`) — defines what plugins
  exist. `plugins.entries[N].name` + an optional `mcp-url` (HTTP) and/or `stdio-jar` (bundled jar,
  classpath-relative, e.g. `plugins/weather-plugin.jar`) + `enabled` (default `true` — gates the
  tool connection only; connecting has real cost, spawning a process or opening an HTTP client).
  A plugin's skill is only ever loaded if a matching `entries[*].name` exists here — directory
  presence under `plugins/` alone is not enough. See `tools.properties`'s own comments for the
  full schema and `src/main/resources/plugins/README.md` for the on-disk layout convention (the
  stdio jar must be a **sibling** of the skill directory, not nested inside it, or
  `ClassPathSkillLoader` will misread it as a skill resource).
- **`tools.properties`** (`com.lantz.airouter.config.SkillsConfig`) — `disabled-names[*]` and
  `disabled-plugins[*]`, unioned into one exclusion set `SkillRegistry` applies to every skill it
  finds, built-in or plugin-sourced. Skills are opt-out: present (and, for plugin skills, listed in
  `tools.properties`) means active unless named here. By convention a plugin's skill name equals
  its plugin name (don't override `name:` in a plugin `SKILL.md`'s front matter), so
  `disabled-plugins` and `disabled-names` are the same exclusion set, just organized two ways.
- **`tools.properties`** (`com.lantz.airouter.tools.ToolConfig`) — `disabled-names[*]`, checked
  **universally** by `ClusterMcpTools` against the fully assembled tool list (internal router
  tools, `activate_skill`, external MCP servers, and plugins) — a tool can be turned off by name
  regardless of source. `ToolConfig.filterTools()` (narration flags + `TOOL_MODE_MAP` usage-mode
  overrides) is unrelated — it's a post-processing hook applied only to external/plugin tools
  before they're merged in, not an on/off switch.

**Wiring, for orientation when tracing tool/skill flow:**

- `PluginRegistry` (`com.lantz.airouter.plugins`) mirrors `ExternalMcpRegistry`'s shape
  (`@PostConstruct init()`, `allToolDefinitions()`, `clients()`, `@PreDestroy closeAll()`,
  protected `createStdioClient`/`createHttpClient` test seams) but does **not** auto-discover
  anything from the classpath — each entry explicitly supplies its own `name` and connection
  details, since the name must stay stable for skill pairing.
- `ClusterConfig.allToolDefinitions()` concatenates `externalMcpRegistry.allToolDefinitions()` and
  `pluginRegistry.allToolDefinitions()` before `ClusterMcpTools` applies `ToolConfig.filterTools()`
  and the universal disabled-names check — plugin tools flow through the exact same
  narration/usage-mode/dashboard pipeline as `mcp.http.servers[*]` tools, no separate code path.
- `SkillRegistry`'s Spring-wired constructor takes `(basePath, pluginsBasePath, PluginProperties,
  SkillsConfig)` — loads `skills/`, then merges in `plugins/` skills filtered by the
  `PluginProperties` whitelist, then removes anything in `SkillsConfig`'s exclusion set. The
  single-arg constructor (`new SkillRegistry("skills")`) loads only built-in skills, no plugin
  merging, no filtering — kept for the many test call sites.
- `DashboardStatusController` probes plugin MCP clients the same way as external ones, under a
  `plugin_<name>` status key (alongside the `mcp_<name>` keys) — note neither currently renders
  in the dashboard UI (`static/index.html`'s service grid is driven by `dashboard.properties`);
  both are present in the `/api/status` JSON only.

## RAG pipeline

The Qdrant contract shared with ingest-watcher (payload keys, collection settings, embedding
model, payload decoding, search and the startup collection check) lives in `~/git/ai/rag-common`
(`com.lantz:rag-common`); `QdrantDirectRetriever`, `RagProbe` and `QdrantCollectionCheck` delegate
to it, so change the contract there, not here.

The retrieval pipeline has two stages:

**Stage 1 — Bi-encoder (Qdrant):** `QdrantDirectRetriever` embeds the current user message with
`AllMiniLmL6V2EmbeddingModel` (384-dim cosine) and fetches the top-`maxResults` candidates from
Qdrant that exceed `minScore`. `QdrantDirectRetriever` (`rag/`) reads Qdrant's own scores and
the payload over the gRPC client (rag-common's `QdrantSearcher`) instead of LangChain4j's
`QdrantEmbeddingStore`, whose search needed the vectors back for its own scoring. The retrievers
are built in `wiring/RagBeans`, which builds the reranker client once for all of them.

**Stage 2 — Cross-encoder reranker:** `TeiScoringModel` (`com.lantz.airouter.rag`) calls
`POST /rerank` on the `reranker` service (`../reranker`, `bge-reranker-v2-m3`, TEI-compatible API)
at `cluster.reranker.url`. The cross-encoder sees the full query + each chunk together, producing
true relevance probabilities in [0, 1]. Any chunk scoring below `cluster.reranker.min-score` (0.7
in `rag.properties`) is dropped before the agent sees it. The reranker reads a chunk's document
summary (ingest-watcher's `summary`, one sentence) on a line before the chunk, where it has one
(ingest-watcher#5, `QdrantDirectRetriever.withSummary`; on the golden set's documentation questions
R@1 0.67 → 0.74, MRR 0.79 → 0.83). When all chunks are dropped, the
agent receives no RAG context (RagAgent gets the `NO_MATCHING_DOCUMENTS` line instead).
When the reranker itself fails (an error, or no answer within `cluster.reranker.timeout`, 10 s),
the chunks keep Qdrant's order and the top `max-survivors` go through, counted as
`airouter.reranker.failures` (Ai-router#12); code search keeps its vector order the same way.

This two-stage approach fixes bi-encoder false positives (e.g. "Flash TV series" retrieving Star
Wars chunks from a Star Trek/Star Wars-dominated collection) by adding a second filter that scores
query-chunk pairs jointly.

Tuned via `retriever.*` (`rag.properties`) and `cluster.reranker.*`
(`rag.properties`):

| Agent | Retriever | Qdrant minScore | maxResults | Reranker minScore |
|-------|-----------|-----------------|------------|-------------------|
| PlannerAgent | plannerRetriever | 0.40 (gate 0.5) | 20 | 0.7 |
| CoderAgent   | coderRetriever   | 0.40 | 20 | 0.7 |
| RagAgent     | ragRetriever     | 0.30 | 20 | 0.7 |
| StrongAgent / FastAgent | generalRetriever | 0.40 (gate 0.5) | 20 | 0.7 |

`maxResults` is 20 to give the reranker enough candidates to find the 1–3 truly relevant chunks.

**RAG in chat (Ai-router#23, 2026-11-22):**
- **Probe gate** (`retriever.planner.gate-min-score`, `retriever.general.gate-min-score`, 0.5;
  0 = off): when the best Qdrant score is below it, the planner's and StrongAgent's retrievers add
  no document and don't ask the reranker (log: "best score … below the gate"). Measured on the
  golden knowledge-base questions (best scores 0.507 and up, median 0.715) and off-topic prompts
  (coding, math, networking: 0.37–0.43; some chit-chat still scores 0.64–0.74, which the reranker
  then drops). `ragRetriever` has no gate: the RAG route always retrieves.
- **Source filter:** a chat request's `metadata.rag_sources` (an array, or one comma-separated
  string, of `source` names such as `baeldung`, `memory-alpha`) limits every knowledge-base
  retriever to those sources while it runs (`rag/RagScope`, a `config/SessionScope` like
  `ProjectScope`, set and cleared in `ClusterService.chat`; rag-common's
  `QdrantSearcher.search(…, sources)` filters on the `source` keyword index). Named sources lift
  the gate. The RAG probe (`auto` routing) still searches every source.
- **Citations:** a RAG answer ends with `**Sources:**` and the documents its chunks came from
  (`rag/RagSources`): best first, one per document, at most 5; a document is its file name without
  extension (an `index.*` page its folder, an RSS feed file its source), with its source in
  brackets, or a link for an RSS item. `RagAgent.answer` returns a `Result` with the retrieved
  contents; streamed, `RagRouteHandler` collects them from `TokenStream.onRetrieved` and sends the
  line after the answer. Session memory keeps the answer without it. The model itself still
  doesn't cite (its system message). A local brainiac (StrongAgent) answer gets the same line from
  the chunks it retrieved (`StrongAnswerService`, whole or streamed; Ai-router#28).

**Reranker service** (`bge-reranker-v2-m3`):
- Runs as the launchd login agent `com.lantz.reranker` on defiant, on its GPU (`--device mps`) —
  see `../reranker/README.md`; restart with `../reranker/restart.sh`.
- Health: `/usr/bin/curl http://defiant.blantz.net:8090/health`
- Config: `cluster.reranker.*` in `rag.properties`; `cluster.reranker.enabled=false` bypasses
  reranking without a code change
- Original design doc: `documentation/historical/Reranker_TEI_Design.md`

Qdrant runs on the NAS (`cluster.qdrant.host`, gRPC port `cluster.qdrant.grpc-port` = 6334 —
**not** 6333 which is REST). Connection settings and the API key are in `rag.properties`.
The router searches the alias `documents` (`qdrant.collection`; rag-common#1, since 2026-11-22),
which names the live collection (ingest-watcher's `qdrant.collection`, which creates and fills it; 384-dim
cosine vectors for AllMiniLmL6V2). A collection filled with another embedding model takes over by
moving the alias (`cluster-build/ops/qdrant/alias.py`); the startup check logs which collection the
alias names.

## Chat memory

Each agent holds per-session history in `SessionMemoryStore` (30-minute idle eviction):

| Client       | Session ID source                          |
|--------------|--------------------------------------------|
| OpenWebUI    | `id` field in the OpenAI request body      |
| Claude Code  | its own session id (`X-Claude-Code-Session-Id`, or `metadata.user_id`); without one, SHA-256 of API key (or IP) + hour bucket |
| React app    | `X-Session-Id` request header              |
| Other OpenAI clients (Spock, Continue.dev) | `openai:` + SHA-256 of client IP + the conversation's first user message |
| Ollama clients (OpenWebUI without an id, Ollama CLI, Reins) | `ollama:` + SHA-256 of client IP + the conversation's first user message; the bare IP only when there is no user message |
| Gemini clients | `X-Session-Id`, else `gemini:` + SHA-256 of client IP + the first user message, else the IP |

Since Ai-router#18 (2026-11-22) no client is keyed by its machine alone when it sends a
conversation, so two windows on one machine keep apart their memory and their held tool calls
(`PendingToolCallStore`, keyed by session). A project scope (`ProjectScope`) is counted per
request, so one request of a session ending doesn't clear another's.

OpenAI clients that send no session id resend the whole conversation every turn, so the first user
message identifies the conversation (`SessionIdExtractor.fromConversation`). The live fast stream
also sends Ollama the earlier turns from the request body, not only the current prompt.

All agents' memory providers write to the one `SessionMemoryStore` under the bare session id, so
the agents share a single history per session. When an OpenAI or Ollama request carries earlier
turns, the protocol service hands them to `ClusterService.useClientHistory`
(`ConversationMemoryService`), which replaces that history with the client's copy (last 40
messages; only user/assistant text turns) before routing. RAG, brainiac and the other routes then
see the same conversation as the fast stream, including turns the fast stream answered (it writes
nothing to memory itself). The first turn of a conversation with a derived session hands over an
empty history, which clears the session: a new conversation that opens with the same message
would otherwise inherit the old one's memory.

**Follow-ups route with the previous question** (`classifier/FollowUp`). A prompt of up to 120
characters that refers back ("it", "its", "that", "this", "they", "he", "his", "she", …) is joined
to the session's previous user question for the `auto` classifier, the RAG probe, RAG/strong
retrieval and a `web_search` query. So is a prompt that matches no routing signal at all
(`PromptClassifier.isFallback`, e.g. "provide me a more detailed contents of the course"), which
in a conversation is usually a continuation. If the joined text still matches no signal, it is
probed: a knowledge-base match goes to `rag`, anything else stays on the `brainiac` default.
For the probe and the knowledge-base search (not the classifier or web search), the joined text
also carries the first sentence of the previous answer (`FollowUp.withPreviousExchange`, ≤200
chars), which often names the subject the question didn't. The `RouteDecision` passes it to
`RagAgent`/`StrongAgent` as the `searchText` `InvocationParameters` entry
(`FollowUp.SEARCH_TEXT`), which `QdrantDirectRetriever` searches and reranks with; without it the
retriever joins pronoun follow-ups itself from the query's chat memory. Tool detection still looks
at the prompt alone, and the model answering gets the prompt as typed plus the history.

**A second search lane: the rewrite** (Ai-router#28, `service/SearchRewriter`,
`cluster.routing.condense.*` in `application.properties`, off by default). For a request with a
session and an earlier question, no tool match, and a route that may search (`auto`, `rag`,
`brainiac`, `plan`), `RouteResolver.resolve` attaches a `SearchRewrite`: the fast model, at
`interactive` in its gate, temperature 0, turns the last 3 exchanges (answers clipped to 300
characters, Sources lines removed) and the typed message into one standalone search query, with
the research's prompt. It starts only when something needs it: `classified` starts it in parallel
with the RAG probe for a searching category, and `RouteDecision.searchParams` waits for it; the
live fast stream and the tool routes never call the model. It never waits past
`cluster.routing.condense.timeout` (1 s) from its start. Guards (`SearchRewriter.accept`): the
first line only, list marker and quotes removed; `NONE`, empty, a "Search query:"/"Here is"
prefix, a refusal, more than 3× the message (at least 120 characters), or the message itself
again mean no second lane. The rules still decide the route and whether to search: the probe tries
the rules' text first and the rewrite only when that misses, and `QdrantDirectRetriever` searches
the rewrite (`FollowUp.SEARCH_REWRITE`) beside the rules' search text, reranks each lane against
its own query, keeps a shared chunk's better score, and applies the gate (best of both lanes),
reranker bar and cap as for one lane. Logs `Rewrite: '<typed>' → '<query>' (N ms)`.
**Search aliases** (`classifier/SearchAliases`, Ai-router#28): the rules' search text, the probe's
text and the rewrite get the documents' name for what they name appended, once: "Java 28" / "Java
version 28" / "Java SE 28" also as "(JDK 28)", the InfoQ articles' word. The user's words stay;
the reranker scored "…changes in Java version 28" 0.269 against the JDK 28 articles and 0.835
with "(JDK 28)" (the bar is 0.7). Add an entry only with a measured case.
**The follow-up eval** (`scripts/followup-eval/run.py`, cases in `cases.json` there; research in
`docs/followup-research/`): 20 multi-turn cases through the running router, scored by the answer's
Sources line, exit 1 below `--min` (15, the rules' score on 2026-11-26). Run it on defiant after
a routing change.

Memory limits (`memory.properties`): Planner, Coder, RAG and Strong use `TokenWindowChatMemory`
at 8 192 tokens (`memory.token-limit.planner` / `.coder` / `.default`); Critics use 3 072
(`memory.token-limit.critic`); FastAgent uses `MessageWindowChatMemory` (40 messages,
`memory.message-limit.fast`). Idle eviction is `memory.session-timeout-minutes` (30).

**Rolling summary of lost turns** (Ai-router#21, `memory/ConversationSummaries`). A conversation
loses turns in three places: a shared window drops its oldest (`SummarizingMemoryStore`, the
store view the planner, coder, RAG, strong and fast windows use; not the critics), the client
history beyond memory's 40 messages (`useClientHistory`), and the turns the live fast stream's
`trim` leaves out. Each goes to `ConversationSummaries.fold`, which asks the fast model, in the
background on one `conversation-summary` thread at `background` priority in the fast node's gate,
to fold them into the session's summary (at most `memory.summary.max-words`, 200). Each user or
assistant turn is folded once however often it is dropped again (clients resend the whole
conversation every turn); a failed call forgets the batch so the next drop retries. The summary
joins the system message after `ConversationSummaries.MARKER` ("Summary of the earlier
conversation …"): the agents read it through the view, which counts it in the window and strips
it again before storing, and the fast stream adds it to its own system message. A request never
waits for it, so the turn that first overflows goes without. It is forgotten with the session's
memory (delete or idle eviction, `SessionMemoryStore.setOnRemove`). Settings `memory.summary.*`
in `memory.properties`; `enabled=false` removes the bean. Logs `Summary: session=… folded N
turn(s)`.

## Durable memory (Ai-router#15)

Facts the user asks the router to remember, kept across restarts and sessions (session memory is
in RAM and goes after 30 idle minutes). `memory/DurableMemory`, settings `memory.durable.*` in
`memory.properties`; `enabled=false` removes it.

- **Writing, only when asked:** a message starting with "remember" ("remember that I deploy with
  deploy.sh", "please remember: …") stores the rest; "forget …" removes the closest fact (the text
  contained in it, else AllMiniLM similarity ≥ `forget-min-score` 0.6); "what do you remember?"
  lists them. `ClusterService.answer` answers these without a model (route `memory` in the trace)
  and records the exchange in session memory; native tool calling and side requests never see them.
  Nothing is extracted from conversations on its own.
- **Reading:** `CategoryRouter.withSkills` appends, after any skill, a `<memory>` block with up to
  `max-injected` (3) facts whose similarity to the prompt is at least `min-score` (0.45), fenced
  as notes, not instructions; it applies to every route that takes skills: the category routes,
  the fast and default routes (`fast`, `fastOrStrong`, which skipped skills before) and the live
  fast stream.
- **Storage:** `~/ai-env/router/memory/facts.json` (id, text, created), written atomically, read
  at startup; at most `max-facts` (500, the oldest go), each at most `max-chars` (500). One store
  for every client: only the user signs in, on the LAN or from outside (see "Outside access").
- **Page:** `/memory` (`static/memory.html`) lists, adds and deletes facts through
  `/api/memory/facts` (GET, POST `{"text"}`, DELETE `/{id}`), which answers the router's own host and
  Spock's (`CodeSearchAccess`'s rule) and 403 to others.

## Warmup

`ModelWarmupService` fires on `ApplicationReadyEvent` and sends a `keep_alive: -1` request
to every Ollama node in parallel, with each backend's `num_ctx`. This pre-loads all models into
GPU memory before the first user request and keeps them resident indefinitely (overriding
Ollama's 5-minute idle eviction). The ONNX embedding model is also pre-initialized on startup.

Each warmup HTTP call retries up to `warmup.retry.max-attempts` times (default 3), waiting
`warmup.retry.delay-ms` between attempts (default 3000). This exists because a full machine
reboot restarts Ollama and the router together — the very first warmup request can race Ollama's
own startup and get a fast, misleading rejection (e.g. `{"error":"model is required"}` or
`{"error":"model '...' not found"}`) even though the model is present, moments before Ollama
would have answered correctly. A plain router-only restart (Ollama already running) never hits
this, so it's only ever observed right after a reboot.

`OLLAMA_KEEP_ALIVE=-1` on the fast node stops LangChain4j's real inference calls from setting the
keep-alive timer back to 5 minutes. On defiant it comes from the login agent
`deploy/com.lantz.ollama-env.plist`, along with `OLLAMA_NUM_PARALLEL=4` and
`OLLAMA_MAX_LOADED_MODELS=3`. A bare `launchctl setenv` is not enough: the Ollama app starts at
login before such an agent runs, so the agent sets the variables and then restarts the app (install
steps in its header). Check `grep -oE "OLLAMA_(NUM_PARALLEL|MAX_LOADED_MODELS|KEEP_ALIVE):[^ ]*"
~/.ollama/logs/server.log | tail -3`.

## Temp-directory housekeeping

- **`mcp-*.jar`** (~24 MB each): bundled stdio MCP servers (`src/main/resources/mcp/*.jar`, e.g.
  mcpsample) are copied out of the fat jar into `java.io.tmpdir` and run as `java -jar <tmp>`
  subprocesses by `ExternalMcpRegistry` / `PluginRegistry`. `McpClientSupport.extractJar`
  (mcpclient) deletes stale `mcp-*.jar` once per JVM, before its first extraction (`StaleJars`).
- **Tomcat dirs**: `TomcatDirectoriesConfig` points embedded Tomcat's base dir and document root
  at fixed dirs under `router.tomcat.dir` (default `~/ai-env/router/tomcat/{base,docbase}`) and
  removes this port's random-named `tomcat.8080.*` / `tomcat-docbase.8080.*` leftovers at startup.

## Access logging

The router's own log is `~/ai-env/router/router.log` (the previous run's is `router.log.last`);
`run.sh` also keeps each run's log as `logs/router-<time>.log` and prunes those and the access logs
after 30 days (cluster-build#20).

Tomcat's access log is enabled and writes one line per request to `~/ai-env/router/logs/ai-router-access.yyyy-MM-dd.log`:

```
2026-06-13 20:34:47 192.168.1.50 "POST /api/chat HTTP/1.1" 200 142 3821ms
2026-06-13 20:34:47 192.168.1.50 "GET /api/tags HTTP/1.1" 200 318 2ms
```

Fields: timestamp, client IP, request line, HTTP status, response bytes, elapsed ms.

Controlled by `application.properties`:
```properties
server.tomcat.accesslog.enabled=true
server.tomcat.accesslog.directory=${user.home}/ai-env/router/logs
server.tomcat.accesslog.prefix=ai-router-access
server.tomcat.accesslog.suffix=.log
server.tomcat.accesslog.file-date-format=.yyyy-MM-dd
server.tomcat.accesslog.pattern=%{yyyy-MM-dd HH:mm:ss}t %a "%r" %s %b %Dms
server.tomcat.accesslog.rotate=true
server.tomcat.accesslog.rename-on-rotate=true
```

To tail live:
```bash
tail -f ~/ai-env/router/logs/ai-router-access.$(date +%Y-%m-%d).log
```

## Source layout

```
src/main/java/com/lantz/airouter/
├── AiRouterApplication.java
├── agents/                        AI service interfaces, built in wiring/AgentBeans
│   ├── PlannerAgent.java          plannerModel (role=plan), plannerRetriever
│   ├── CoderAgent.java            coderModel (role=code), coderRetriever
│   ├── Critic1Agent.java          critic1Model (role=review) — correctness/bugs
│   ├── Critic2Agent.java          critic2Model (role=review) — design/security
│   ├── RagAgent.java              fastModel + fastStreamingModel (role=fast), ragRetriever
│   ├── FastAgent.java             fastModel (role=fast), general chat
│   └── StrongAgent.java           strongModel (role=brainiac), built in ClusterConfig
├── classifier/
│   ├── PromptClassifier.java      heuristic complexity/category classifier (auto routing)
│   ├── SemanticRouter.java        embedding-based route classifier (routes.tsv)
│   └── FollowUp.java              follow-up routing/search text
├── cloud/                         Cloud gate (see "Cloud gate")
│   ├── CloudGate.java             privacy switch, daily budget, JSONL call log, LAN check, guard()
│   ├── GatedChatProvider.java     CloudChatProvider wrapper: check, call, record
│   ├── CloudBlockedException.java / CloudProperties.java (cluster.cloud.*)
│   ├── CloudMetrics.java          router.cloud.budget.remaining.usd gauge
│   └── CloudStatusController.java GET /api/cloud/status
├── code/                          Code search (see "Code search")
│   ├── CodeIndexer.java           git ls-files → chunk → embed → code_v3; timer + POST /api/code/index
│   ├── CodeChunker.java / CodeChunk.java   JavaParser methods/types; sections for other languages
│   ├── CodeGraph.java / CodeRepos.java     per-repo graphs (local or .ua); repo discovery
│   ├── LocalGraph.java                     a repo's graph from its doc comments and imports
│   ├── CodeIndexStore.java        Qdrant code_v3: ensure, hashes, replace file, search, chunks
│   ├── CodeEmbedder.java / TeiEmbedder.java   MiniLM or the reranker service's /embed (Qwen3)
│   ├── CodeKeywordIndex.java      BM25 over identifiers, in memory
│   ├── CodeSearchBeans.java       the embedder and keyword index beans
│   ├── CodeSearchService.java     vector + keyword lanes, RRF, rerank, graph context; Markdown
│   ├── CodeContextRetriever.java  planner/coder context
│   ├── ProjectScope.java          per-session repo from metadata.project (Spock projects)
│   ├── CodeSearchController.java  /api/code/search, /status, /index
│   └── CodeSearchProperties.java  cluster.code-search.*
├── config/                        settings the other packages read (no bean wiring: see wiring/)
│   ├── SessionScope.java          per-session value held while a request runs (ProjectScope, RagScope)
│   ├── LocalConfig.java           router-side config interface (moved out of frontend-protocols)
│   ├── QdrantConfig / RerankerConfig / RetrieverConfig / DashboardProperties
│   ├── SpockWebConfig.java        Spock CORS origin + /chat redirect
│   ├── MealieHelperWebConfig.java /mealie redirect
│   ├── TomcatDirectoriesConfig.java  fixed Tomcat base/docbase dirs
│   ├── RequestLoggingFilter.java  inbound request logging filter
│   ├── RequestTokens.java / TokenUsageMetrics.java  per-request and per-model token counts
│   └── SkillsConfig.java          @ConfigurationProperties("skills") — disabled-names/-plugins
├── controller/
│   ├── AdminController.java            POST /api/admin/refresh, GET /api/admin/health
│   ├── DashboardStatusController.java  GET /api/status health proxy
│   ├── FeedbackController.java         thumbs up/down on a traced request
│   └── ImageController.java            GET /images/{filename}; image.dir + eviction
├── jobs/                          Scheduled jobs (see "Scheduled jobs"): JobScheduler, JobFile,
│                                  JobSpec, PromptJobRunner, IssueClient, JobsConfig, JobsController;
│                                  the briefing: BriefingJob, FeedItems, TopicClassifier,
│                                  BriefingSelector, MoreReading, BriefingRenderer, Mailer
├── gate/                          Node gates (see "Node gates")
│   ├── NodeGate.java              one node: slots per model, priority line, max wait, starvation
│   ├── NodeGates.java             all nodes (by id or URL), Micrometer gauges + wait timer
│   ├── BackgroundChat.java        a gated background /api/chat call (summaries, rewrites, jobs)
│   ├── GatedHttpClient.java       LangChain4j HttpClient decorator for the agents' Ollama models
│   ├── OllamaGatewayController.java  /ollama/{node}/api/* pass-through
│   ├── GateStatusController.java  GET /api/gates
│   ├── GateProperties.java        cluster.ollama.*, cluster.node.*, cluster.gate.*
│   └── Priority.java / NodeBusyException.java
├── memory/
│   ├── ChatMemoryConfig.java      ChatMemoryProvider beans per agent
│   ├── SessionMemoryStore.java    ConcurrentHashMap with idle eviction
│   ├── DurableMemory.java         remembered facts across restarts (Ai-router#15), + Config, Controller
│   ├── ConversationSummaries.java rolling summary of lost turns (fast model, background)
│   ├── SummarizingMemoryStore.java the shared windows' view: summary in, dropped turns out
│   └── PendingToolCallStore.java  tool calls awaiting confirmation
├── plugins/                       Plugins (see "Plugins")
│   ├── PluginProperties.java      @ConfigurationProperties("plugins") — plugins.entries[*]
│   └── PluginRegistry.java        @Component — connects each enabled entry's tool server(s)
├── provider/
│   ├── ProxyService.java          forwards requests to non-Ollama (cloud) backends + vision passthrough
│   └── ChatTurns.java             session history → cloud-chat ChatTurns
│   (CloudChatProvider, OpenAiCompatibleChatProvider, AnthropicMessagesChatProvider,
│    CloudChatRequest/Response/Exception, CloudHttp → com.lantz:cloud-chat, ../cloud-chat)
├── rag/
│   ├── RagProbe.java              top-1 Qdrant check: does an auto factual question go to RAG?
│   ├── QdrantDirectRetriever.java Qdrant stage 1, probe gate, source scope, reranker stage 2
│   ├── RagScope.java              per-session sources from metadata.rag_sources (Ai-router#23)
│   ├── RagSources.java            the "Sources:" line under a RAG answer
│   ├── QdrantCollectionCheck.java startup collection check (rag-common)
│   └── TeiScoringModel.java       cross-encoder reranker client (/rerank)
├── registry/                      dynamic backend topology (backends[*] props)
│   ├── BackendEntry.java          immutable backend snapshot
│   ├── BackendType.java           OLLAMA | OPENAI | ANTHROPIC | GEMINI
│   ├── BackendConfig.java         @ConfigurationProperties binding of backends[*]
│   ├── BackendRegistry.java       live model index + health + periodic refresh
│   ├── BackendHealthMonitor.java / OllamaPsMetrics.java  health probes, loaded-model gauges
│   ├── FailoverChatModel.java / FailoverStreamingChatModel.java  a role over several hosts
│   └── ModelWarmupService.java    pre-loads all models at startup, sets keep_alive=-1
├── service/                       see "Routing classes"; plus Role, RouteHandler impls,
│                                  GroqService / GeminiCloudService / AnthropicCloudService,
│                                  CloudPrompts, StreamAwait
├── skills/                        Agent Skills (see "Agent Skills" and "Plugins")
│   ├── SkillRegistry.java         @Component — loads skills, catalogue + activate_skill
│   └── override/                  permanent divergence from dev.langchain4j.skills.*
├── tools/                         RouterTool beans (one class per tool)
│   ├── GenerateImageTool.java / WebSearchTool.java / FetchPageTool.java / SearchCodeTool.java
│   ├── RouterTool.java / ClusterToolDefinition.java / ImageCaptions.java
│   ├── MissingToolArgumentsException.java
│   ├── ClusterMcpTools.java       implements McpToolProvider; internal + external tools
│   ├── LlmToolAdapter.java        RouterTools → LangChain4j tool specs for StrongAgent
│   ├── McpToolRefresher.java / ListToolsRunner.java
│   └── ToolConfig.java            @ConfigurationProperties("tools") — narration/usage-mode
│                                  overrides (filterTools) + universal disabled-names
├── utils/
│   ├── ProgressContext.java / ToolMode.java / UrlGuard.java / OutboundGuard.java
│   └── ToolUtils.java             streaming/collection helpers
└── wiring/                        top-level bean wiring; may depend on every other package
    ├── OllamaModelFactory.java    per-role option table (Role); builds each chat bean and its
    │                              streaming twin from one OllamaChatRequestParameters
    ├── AgentBeans.java            the six specialist agents (AiServices.builder, Ai-router#34)
    ├── ClusterConfig.java         StrongAgent (tools, fenced RAG template), request logging;
    │                              implements LocalConfig
    ├── ModelBeans.java            the agents' chat models and streaming twins, per role
    │                              (FailoverChatModel over a role's backends, Ai-router#17)
    └── RagBeans.java              embedding model, Qdrant client, retrievers, one reranker client

No package cycles (ArchUnit's noCycles rule, build-logic): a lower package never imports a higher
one. Roughly, bottom to top: utils, feedback, metrics, config, gate, cloud, registry, rag, code,
memory, tools, service, controller, wiring. Need a higher package's behaviour lower down? Add a
small interface in the lower package (tools.ImageCaptions is implemented in service).

src/main/resources/
├── application.properties         main config; imports the files below
├── cluster.properties             topology defaults (overridden by ~/ai-env/cluster/cluster.properties)
├── backends.properties            backends[*] registry
├── mcp.properties                 MCP server identity/transport + external HTTP MCP servers
├── tools.properties             plugins.*, skills.*, tools.* (one file since Ai-router#25)
├── rag.properties / memory.properties   rag: qdrant.*, cluster.reranker.*, retriever.*
├── image.properties / dashboard.properties
├── mcp/mcpsample-1.0.0.jar        bundled weather MCP subprocess (get_weather_forecast)
├── plugins/README.md              plugin layout convention (flat-jar-sibling rule)
├── skills/README.md               Agent-Skills format docs (ignored by the loader)
├── routing/routes.tsv             SemanticRouter examples
└── static/index.html              Cluster dashboard
```

The generic wire-format protocol layer (Anthropic/OpenAI/Ollama/Gemini controllers, services,
stream writers and error advice, FormatAdapter, SessionIdExtractor, the `ChatBackend` SPI) lives in
**`com.lantz:frontend-protocols:3.3.2-SNAPSHOT`** (`../frontend-protocols`, package `com.lantz.protocol`).
It is component-scanned via `scanBasePackages = {"com.lantz.airouter", "com.lantz.protocol"}`.
The external MCP client (`ExternalMcpRegistry`, `McpClientSupport`) lives in `com.lantz.mcpclient`.

## Protocol package design

`com.lantz:frontend-protocols` contains generic wire-format protocol code with no dependency on
the private cluster and no LLM calls — the one seam is `ChatBackend` (implemented by
`ClusterService`). To change the protocol layer, edit that library and check both with
`cd ~/git/ai/cluster-build && ./check-all.sh frontend-protocols`.

## Agent wiring

Every agent is built with `AiServices.builder` from beans named by `@Qualifier` (there are
several `ChatModel` beans): the six specialists in `wiring/AgentBeans`, StrongAgent in
`ClusterConfig`. Until Ai-router#34 the specialists were `@AiService` interfaces wired by
`langchain4j-spring-boot4-starter` in EXPLICIT mode; that was the starter's only use, so it was
dropped.

| Interface    | chatModel     | chatMemoryProvider    | contentRetriever  | Notes |
|--------------|---------------|-----------------------|-------------------|-------|
| PlannerAgent | plannerModel  | plannerMemoryProvider | plannerRetriever  | documents (`retriever.planner.*`, reranker), then matching code (`CodeContextRetriever`) |
| CoderAgent   | coderModel    | coderMemoryProvider   | coderRetriever    | matching code only (`CodeContextRetriever`); nothing when code search is off |
| Critic1Agent | critic1Model  | critic1MemoryProvider | —                 | thinking off — correctness/bugs |
| Critic2Agent | critic2Model  | critic2MemoryProvider | —                 | thinking off — design/security |
| RagAgent     | fastModel + fastStreamingModel | ragMemoryProvider | ragRetriever | minScore=0.30, maxResults=20, reranker; `answerStream` streams |
| FastAgent    | fastModel     | fastMemoryProvider    | —                 | no retriever — RAG goes through RagAgent |
| StrongAgent  | strongModel   | strongMemoryProvider  | generalRetriever  | minScore=0.40, maxResults=20, reranker; built programmatically in ClusterConfig with the LLM-mode tools |

Only StrongAgent has tools (`web_search`, `fetch_page` and every external MCP tool in `BOTH`/`LLM`
mode, via `ClusterMcpTools.llmTools()`); the other agents have no `@Tool` wiring — tool invocations
go through the MCP / keyword path.

Untrusted text (Ai-router#9): a StrongAgent call to a tool with `requiresConfirmation` (every
external tool that isn't read-only, e.g. git-agent's write tools) isn't run. `LlmToolAdapter` parks
it in `PendingToolCallStore` and tells the model to ask the user; the user's "yes" next turn runs it
through `KeywordToolDispatcher.toolStep`, "no" cancels. `web_search`/`fetch_page` results reach the
model fenced as untrusted data, and the retrieved RAG chunks are injected under
`ClusterConfig.RAG_TEMPLATE` (reference data, not instructions). The read-only tools that send text off
this network run only past `utils/OutboundGuard` (Ai-router#33), which reads the session's
memory when the call comes: `fetch_page`'s URL must appear in a user message, a tool result or a
retrieved document (fragment, trailing slash, scheme and host case aside), so a URL the model
composes (`https://x/?q=<the conversation>`) never runs unasked; a `web_search` query may not carry
a URL nobody gave, a 24+ character letters-and-digits token (a key) or more than 300 characters;
`get_weather_forecast` no argument over 100 characters. A call it stops is held for the user's
"yes" like a write tool (`router_tool_calls_total{outcome="held"}`). The keyword path and `/mcp`
calls aren't checked: there the user or the client chose the call. (This is why
the `activate_skill` tool does not work on the local chat path — see "Agent Skills".)

## Client connection settings

**Claude Code:**
```bash
export ANTHROPIC_BASE_URL=http://defiant.blantz.net:8080
export ANTHROPIC_API_KEY=local
export ANTHROPIC_MODEL=claude-sonnet-5-5   # any claude-* routes to FastAgent
```

**Continue.dev** (`~/.continue/config.json`):
```json
{
  "models": [{
    "title": "Private Cluster",
    "provider": "openai",
    "model": "auto",
    "apiBase": "http://defiant.blantz.net:8080/v1",
    "apiKey": "local"
  }]
}
```

**OpenWebUI:** Set Ollama Base URL to `http://defiant.blantz.net:8080`, default model `auto`.

**Ollama CLI:** Go's URL resolver strips the `/ollama` path prefix, so use the bare host:
```bash
OLLAMA_HOST=http://defiant.blantz.net:8080 ollama list
OLLAMA_HOST=http://defiant.blantz.net:8080 ollama run auto
```

**React / React Native:**
```js
const client = new OpenAI({
  baseURL: 'http://defiant.blantz.net:8080/v1',
  apiKey: 'local',
  dangerouslyAllowBrowser: true,
});
// Include X-Session-Id header for memory continuity
```

## Key dependency notes

- **Spring Boot `4.2.0`** (Spring Framework 7.1, Tomcat 11 / Servlet 6.1; since 2026-11-21).
  `spring-boot-starter-webmvc` (Boot 4's name for the web starter); `TomcatServletWebServerFactory`
  is `org.springframework.boot.tomcat.servlet` now. Tomcat is pinned to `11.0.29` by
  `build-logic`'s `lantz.app-conventions` (Boot 4.2.0 manages 11.0.27).
- **Jackson 2 everywhere in our code, Jackson 3 only inside Boot.** Boot 4 defaults to Jackson 3
  (`tools.jackson.*`); the router, the `com.lantz` libraries (`JsonNode`/`ObjectNode` in
  frontend-protocols' controllers) and LangChain4j are Jackson 2. `spring-boot-jackson2` (in
  `build.gradle`) plus `spring.http.converters.preferred-json-mapper=jackson2` keep Spring MVC's
  converters and the injected `ObjectMapper` bean (`CloudGate`, `GeminiCloudService`) on Jackson 2
  (`build-logic/README.md`, "Spring Boot 4 and Jackson"). Jackson 2 is Boot 4.2.0's managed
  `2.21.8`; never set `jackson-bom.version` (the Jackson 3 BOM in Boot 4).
- **LangChain4j BOM `1.24.1`** — imported in `build.gradle` (`dev.langchain4j:langchain4j-bom`):
  `langchain4j` (AiServices), `langchain4j-ollama` and `langchain4j-embeddings-all-minilm-l6-v2`
  (beta line, `1.24.1-beta34`). Not declared (Ai-router#34): the Spring starter (the agents are
  built in `wiring/AgentBeans`), `langchain4j-qdrant` (unused; the Qdrant client, `1.20.0`, comes
  from rag-common) and `langchain4j-mcp` (mcpclient exports it as `api`, with
  `langchain4j-http-client-jdk`).
- **gRPC `1.84.1`** (Qdrant client): Boot 4.2.0 manages grpc-java; don't force a version (any
  gRPC since 1.73.0 bundles a Netty that uses VarHandles).
- **Logback pinned to `1.6.6`** (`dependencyManagement` in `build.gradle`, Spring Boot 4.2.0's
  version) so no transitive dependency can pair an older logback-classic with a newer logback-core
  (`AbstractMethodError` at startup).
- **SSE**: Spring 7's `SseEmitter` writes `data: ` (with a space) and `event:`; the Gemini stream
  is written straight to the `HttpServletResponse` as `data: {json}` (the Gemini CLI needs the space).
- **Exactly one `HttpClientBuilderFactory` on the classpath, and no `-D` pin.**
  `langchain4j-http-client-jdk` (via `langchain4j-mcp`) is the only implementation. The plain
  `langchain4j-ollama` module is used rather than `langchain4j-ollama-spring-boot-starter`: the
  starter's autoconfig hard-references `langchain4j-http-client-spring-restclient`, which adds a
  second implementation (a `ServiceHelper` "Found 2 implementations" startup warning, plus an
  `IllegalStateException` at build time unless pinned with
  `-Dlangchain4j.http.clientBuilderFactory`). Every `OllamaChatModel`, including `fastModel`, is
  built in `ClusterConfig` / `OllamaModelFactory`. The `langchain4j.ollama.chat-model.*` keys in
  `application.properties` are plain config read by `GenerateImageTool`, not starter
  configuration. Don't re-add the starter (or anything else that pulls in
  `langchain4j-http-client-spring-restclient` / `langchain4j-http-client-spring-boot4-restclient`) without removing the other implementation.
- **`truncate(false)` on every `OllamaChatModel`/`OllamaStreamingChatModel` bean.** Ollama's
  server-side default (`truncate=true`) silently drops the front of an over-long prompt and answers
  from what's left, with a normal `200` and no signal anywhere that content was lost. With
  `truncate(false)` Ollama returns an error instead when a prompt exceeds `numCtx`, so an
  over-budget request fails loudly rather than the coder/critic/RAG pipeline silently reviewing a
  truncated file or dropped context.
- **Explicit tool error handlers on `StrongAgent`** (`ClusterConfig.strongAgent`, the only agent
  with tools). LangChain4j 1.21 logs a `ToolErrorHandlingNotice` warning when they're left at the
  defaults, which are due to change. Bad tool arguments go back to the model so it can retry
  (`sendExceptionMessageToLlm`). A failing tool sends the model a generic "tool failed" message
  (`sendGenericMessageToLlmUnlessVisibleToLlm`) rather than the raw exception text, which can carry
  URLs, paths or downstream responses, so the answer still completes without that tool. To show
  the model a specific message, a tool throws `ToolErrorVisibleToLlm`.
- **Cloud "brainiac" providers** (`GroqService`, `GeminiCloudService`, `AnthropicCloudService`;
  `groq.*`, `gemini.*`, `anthropic-cloud.*` in `application.properties`). Every call goes through
  `CloudGate` and is refused while `cluster.cloud.enabled=false` (the default; see "Cloud gate").
  Each is disabled while its API key is blank, and `cluster.brainiac.provider=local` keeps "brainiac" on StrongAgent (also the code default when the
  property is missing or unrecognised, so a typo never sends brainiac answers to the cloud).
  Models are set there (`groq.verify-model`, `gemini.model`, `anthropic-cloud.model`). Current
  Gemini and Claude models reason before answering, so `max-tokens` (16000) covers reasoning plus
  the reply and an empty answer is an error, not a blank string. `AnthropicCloudService` reads only
  `text` blocks (a response can start with `thinking` blocks), raises `stop_reason: "refusal"` as
  an error, sends `output_config.effort` (`anthropic-cloud.effort`, default `high`), and opts into
  server-side refusal fallback (`fallbacks: "default"`, beta `server-side-fallback-2026-07-01`; on
  Sonnet 5.5 it retries only `cyber` and `frontier_llm` declines). It still sends
  `anthropic-version: 2023-06-01`; moving to `2026-10-21` is a header change, since it sends no
  sampling parameters or documents.
- **`com.lantz:mcpserver:2.1.1-SNAPSHOT`** — the MCP server library (see `../mcpserver`), on the official
  MCP Java SDK. **`com.lantz:mcpclient:2.0.1-SNAPSHOT`** — the external MCP client (`ExternalMcpRegistry`),
  on `langchain4j-mcp`.
- **`com.lantz:cloud-chat:1.0.1-SNAPSHOT`** — the OpenAI-compatible and Anthropic Messages chat clients
  (see `../cloud-chat`) used by `ProxyService`, `GroqService`, `GeminiCloudService` and
  `AnthropicCloudService`; also used by mealie-helper. History is passed as `ChatTurn`s
  (`provider/ChatTurns.of` maps LangChain4j messages).
- **`com.lantz:app-commons:1.0.0-SNAPSHOT`** — only for `GuardedFetcher` (`fetch_page`, image source
  URLs; Ai-router#42), which brings Apache HttpClient 5 (Boot's managed version).
- **`com.lantz:frontend-protocols:3.3.2-SNAPSHOT`** — the wire-format protocol layer (see
  `../frontend-protocols`). **`com.lantz:rag-common:1.0.1-SNAPSHOT`** — the Qdrant contract shared with
  ingest-watcher. All four libraries come from source when built through `~/git/ai/cluster-build`.
- **Lombok `1.18.48`** (the first release that supports JDK 27) (`compileOnly` + `annotationProcessor`, plus the test-scope equivalents)
  generates simple accessors (e.g. `BackendConfig`, `RerankerConfig`). The root `lombok.config`
  sets `lombok.addLombokGeneratedAnnotation = true`, so every generated member carries
  `@lombok.Generated` and JaCoCo excludes it from coverage.
- **`langchain4j-embeddings-all-minilm-l6-v2`** — bundles an ONNX model (~80 MB). Expected.
- **`OllamaImageModel`** is not used. Image generation calls Ollama's `/api/generate` directly via
  `java.net.http.HttpClient` with `HTTP_1_1` forced (Ollama's HTTP/2 implementation silently drops
  large image responses).
- **Qdrant gRPC port is 6334**, not 6333 (REST). Connecting to 6333 returns HTTP/1.1 text
  and gRPC throws "First received frame was not SETTINGS" (hex `485454502f` = `HTTP/`).

## Build quality gates

Conventions come from the `lantz.app-conventions` plugin in `../build-logic`. `./gradlew check`
(and therefore `build`) runs three gates:

- **Spotless** (google-java-format) — `compileJava` depends on `spotlessApply`, so sources are
  auto-formatted on every build.
- **PMD** (`7.29.0`, the shared ruleset from build-logic) — runs on main sources (`pmdMain`, after
  `test`); `pmdTest` is disabled.
- **JaCoCo coverage verification** (`jacocoTestCoverageVerification`, wired into `check`) —
  enforces **LINE ≥ 0.95 AND BRANCH ≥ 0.95**. Coverage excludes
  `**/AiRouterApplication.class` and `**/agents/**` (`coverageExcludes` in `build.gradle`).

`./gradlew bootJar` builds the deployable artifact without running these gates. The OWASP
`dependencyCheckAnalyze` task is configured (fails on CVSS ≥ 7) but opt-in — not wired into
`check`/`build`. `withJavadocJar()` + the `expandJavadoc` task render Javadoc into `javadoc/`.

**Mutation testing** (`./gradlew pitest`, not part of `check`): 96.6% on 2026-12-03 (6,441
mutants, 221 survivors; was 82.8%). Most survivors left are equivalent mutants (log-only values,
boundaries with the same result, guards whose other branch ends the same way). Mutation-focused
tests are the `*MutationTest` classes; log-only branches are checked with a logback
`ListAppender` (`config/LogCapture`, `rag/LogCapture`, `code/CodeLogCapture`).

## Licence headers

Every new file carries the licence notice (cluster-build#55; the rule is in `~/git/ai/CLAUDE.md`,
"Licence headers on every new file"). Java: Spotless adds it on compile. Shell, Python, JavaScript
and TypeScript: add `# SPDX-License-Identifier: GPL-3.0-or-later` and
`# Copyright (C) 2026 Brian Lantz` (`//` in JS/TS) after any `#!` line, or run
`python3 ../cluster-build/ops/lint/licence_headers.py apply .`. CI's lint fails a push without them.
