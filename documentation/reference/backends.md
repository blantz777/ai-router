# Backends: failover, node gates, the Apple model, effort, warmup

Reference for the router, moved out of `CLAUDE.md` (Ai-router#46). A section named in quotes
that isn't in this file is found through the table "Reference by topic" in `CLAUDE.md`.

## Failover and backend health (Ai-router#17)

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

## Node gates (per-model queues, enhancement #9)

Every Ollama call goes through a gate (package `net.blantz.airouter.gate`; plan and measurements:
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
(`deploy/net.blantz.ollama-env.plist`), so `ultra128=4`. The MLX runner on `ultra64` and `m2max`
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

## Apple on-device model (`apple`, `apple-advanced`)

Apple's Foundation Model, served by `fm serve` (macOS 27.2+) as an OpenAI Chat Completions API on
each Mac that runs it — login agent `net.blantz.fm-serve`, installed with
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
`deploy/net.blantz.ollama-env.plist`, along with `OLLAMA_NUM_PARALLEL=4` and
`OLLAMA_MAX_LOADED_MODELS=3`. A bare `launchctl setenv` is not enough: the Ollama app starts at
login before such an agent runs, so the agent sets the variables and then restarts the app (install
steps in its header). Check `grep -oE "OLLAMA_(NUM_PARALLEL|MAX_LOADED_MODELS|KEEP_ALIVE):[^ ]*"
~/.ollama/logs/server.log | tail -3`.
