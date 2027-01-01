# Private AI Cluster — LangChain4j Router

Spring Boot 4.2.0 application that acts as the single entry point for all AI clients on the LAN.
Accepts OpenAI, Anthropic, Ollama, and Gemini wire formats (via `net.blantz:frontend-protocols`);
routes to the correct LangChain4j agent on the correct cluster node (or proxies to a cloud
backend); exposes MCP tools via the `net.blantz:mcpserver` library.

Dated change history and incident write-ups live in
[`documentation/HISTORY.md`](documentation/HISTORY.md); this file describes the code as it is.
It holds what every session needs (build and run, topology, endpoints, the source map); the rest
of the reference is in `documentation/reference/`, listed under "Reference by topic" below
(Ai-router#46). Read the topic file before working in its area.

Spock (chat web app, `~/git/ai/spock`) and the Mealie recipe helper (`~/git/ai/mealie-helper`) are
separate services. The router only allows Spock's origin (`cluster.spock.url`) on `/v1/**` (CORS)
and redirects `/chat` there (`config/SpockWebConfig`), and redirects `/mealie` to
`cluster.mealie-helper.url` (`config/MealieHelperWebConfig`).

## Build & run

Build through the composite build in `~/git/ai/cluster-build`, which substitutes every `net.blantz:*`
library with its sibling's source (no publish step):

```bash
cd ~/git/ai/cluster-build
./check-all.sh ai-router           # Spotless, PMD, tests, coverage for the router
./check-all.sh frontend-protocols  # a library + everything that depends on it (incl. the router)
./gradlew :ai-router:bootJar       # build/libs/ai-router-0.0.1-SNAPSHOT.jar
```

`./gradlew bootJar` inside this directory also works; it then resolves the library snapshots from
the `ai` org's Maven registry on Forgejo (repository from `net.blantz.app-conventions`, credentials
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
daemon `net.blantz.ai-router` (`deploy/net.blantz.ai-router.plist`; one-time install steps are in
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
(:8090); the M1 Ultra 64GB (10.0.1.246) runs plan `qwen3.6:35b-mlx` and code `muse-glimmer-1.5:30b`;
the M2 Max (10.0.1.247) runs critics + vision on `qwen3.6:35b-mlx`; Whisper is on studio3 (10.0.1.245:9000); mini3 (10.0.1.248)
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

## API endpoints

| Path                   | Method | Format              | Client           |
|------------------------|--------|---------------------|------------------|
| `/v1/messages`         | POST   | Anthropic           | Claude Code (stream:true supported) |
| `/v1/messages/count_tokens` | POST | Anthropic        | Token-count endpoint (from `frontend-protocols`) |
| `/v1/chat/completions` | POST   | OpenAI              | Continue.dev, Spock, React apps |
| `/v1/responses`        | POST   | OpenAI Responses    | Codex CLI (stream and not; nothing stored, `previous_response_id` refused) |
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
| `/api/reference/search` | GET   | JSON                | Search of the mirrored language references (`q`, `source` repeatable, `limit`); home network only; 503 with the reason when the collection can't be searched — see "Reference search" |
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
| `/api/cloud/status`    | GET    | JSON                | Cloud gate: on/off, why blocked, today's spend and calls, escalation target, latest calls, each model's answered calls and tokens today, what is parked |
| `/api/cloud/chains`    | GET    | JSON                | The verify and escalate chains: each member in order, whether it would be asked now and why not (see "Cloud chains") |
| `/ollama/{node}/api/*` | GET/POST | Ollama (pass-through) | One node's Ollama, inside its gate: body and NDJSON stream passed through; `X-Cluster-Priority` header; 503 when busy — see "Node gates" |
| `/api/gates`           | GET    | JSON                | Each node's gate: slots per model, in flight, each model's line (dashboard) |
| `/chat`, `/mealie`     | GET    | redirect            | To Spock / mealie-helper |
| `/evals/`              | GET    | HTML (static)       | The coding eval report, from `cluster.evals.report-dir` (`~/ai-env/evals/report`, written by `evals/run.py`; `config/EvalsWebConfig`) |
| `/`                    | GET    | HTML                | Cluster dashboard |
| `/actuator/health`     | GET    | Spring              | Health check     |

## Reference by topic

The rest of the reference is in `documentation/reference/`, one file per area. **Read the file
before working in its area**; a section this file or the code comments name in quotes (see
"Node gates") is in the file that lists it here.

| File | Read it when | Sections |
|---|---|---|
| `documentation/reference/backends.md` | changing how a model call reaches a node: backend health and failover, the per-model queues, the `apple` route, gpt-oss effort, the startup warmup | Failover and backend health (Ai-router#17); Node gates (per-model queues, enhancement #9); Apple on-device model (`apple`, `apple-advanced`); Reasoning effort (gpt-oss); Warmup |
| `documentation/reference/routing.md` | changing how a request is routed: aliases, the classifiers, the RAG probe, keyword tools' place in it, native tool calling, structured output | Routing logic (Routing classes (`net.blantz.airouter.service`)); Native tool calling; Structured output (Ai-router#14) |
| `documentation/reference/streaming.md` | changing `ClusterService.chat`, what streams and what arrives in one piece, or tool narration | Streaming (One chat flow) |
| `documentation/reference/tools.md` | adding or changing a router tool, an MCP server, a skill or a plugin, or what an agent is wired to | Tools (MCP tools (via `net.blantz:mcpserver`), Image prompt enhancement, Image serving, Claude Code MCP configuration, How MCP tool invocation works); Agent Skills; Plugins; Agent wiring |
| `documentation/reference/rag.md` | changing retrieval, the reranker, citations, the code index or search, the reference search, FIM completion or the embeddings endpoints | RAG pipeline; Code search; Reference search (ingest-watcher#12); Code autocomplete and embeddings |
| `documentation/reference/memory.md` | changing session ids, session history, follow-up handling, the search rewrite, summaries or remembered facts | Chat memory; Durable memory (Ai-router#15) |
| `documentation/reference/observability.md` | adding or reading a metric, a span, the feedback log, the access log, or the temp-directory cleanup | Feedback on answers (spock#12); Metrics (Ai-router#1 phase D) (Traces (Ai-router#1 phase G)); Access logging; Temp-directory housekeeping |
| `documentation/reference/media.md` | changing `/v1/audio/speech`, `/v1/audio/music`, `/v1/images/art` or the model swaps that make room for them | Text to speech (cluster-build#19); Song generation; Picture generation |
| `documentation/reference/jobs.md` | changing `jobs.yaml` handling, a job kind, issue-tied jobs or the briefing | Scheduled jobs (cluster-build#9) (The morning briefing (cluster-build#11)) |
| `documentation/reference/cloud.md` | touching anything that can call a model off the LAN: the privacy switch, the budget, the call log, escalation, the chains of cloud providers and what parks one | Cloud gate: privacy switch, budget, escalation; Cloud chains: failover, cooldowns, free allowances; OpenRouter |
| `documentation/reference/dependencies.md` | changing a dependency or its version, the HTTP client, Jackson, cloud providers' settings, or the protocol layer | Key dependency notes; Protocol package design |
| `documentation/reference/clients.md` | setting up a client (Claude Code, Continue.dev, OpenWebUI, Ollama CLI, a React app) against the router | Client connection settings |

## Rules that hold everywhere

Short forms of rules whose reasons are in the topic files; they are here because breaking one is
easy without having read its file.

- **Skills live in two places.** A skill git-agent uses is a copy in
  `Ai-router/src/main/resources/skills/<name>/` and `git-agent/src/main/resources/skills/<name>/`:
  change both in the same change (`tools.md`, "Agent Skills").
- **Nothing leaves the LAN uncounted.** A new call to a model host goes through `CloudGate`
  (`cloud.md`), and a new Ollama call through a node gate (`backends.md`, "Node gates").
- **Fetching for a model** goes through `UrlGuard.fetcher` (app-commons' `GuardedFetcher`), never a
  plain HTTP client (`tools.md`).
- **Our code is Jackson 2** (`com.fasterxml`); never set `jackson-bom.version`. **One
  `HttpClientBuilderFactory`**: don't add `langchain4j-ollama-spring-boot-starter` or a
  `langchain4j-http-client-spring*` module. Every Ollama model bean keeps `truncate(false)`
  (`dependencies.md`).
- **Same host and model, same `num_ctx`**, or Ollama reloads the model (see "Cluster topology").
- **No package cycles**: the order is under "Source layout".

## Source layout

```
src/main/java/net/blantz/airouter/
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
│   ├── GatedChatProvider.java     CloudChatProvider wrapper: check, call, record, report to CloudLimits
│   ├── CloudChain.java            asks a chain of providers in order (verify, escalate, brainiac)
│   ├── CloudLimits.java           which models are parked after a failure, until when
│   ├── CloudModel.java            a provider as a chain uses it (the four cloud services)
│   ├── CloudBlockedException.java / CloudProperties.java (cluster.cloud.*)
│   ├── CloudMetrics.java          router.cloud.budget.remaining.usd gauge
│   └── CloudStatusController.java GET /api/cloud/status, /api/cloud/chains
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
├── reference/                     Reference search (see "Reference search")
│   ├── ReferenceSearchService.java    the declared collection `reference`: query embedded with its
│   │                              model's instruction, searched through the alias, reranked;
│   │                              says plainly when it is not available
│   ├── ReferenceSearchController.java GET /api/reference/search (home network only)
│   └── ReferenceSearchProperties.java cluster.reference-search.*
├── config/                        settings the other packages read (no bean wiring: see wiring/)
│   ├── SessionScope.java          per-session value held while a request runs (ProjectScope, RagScope)
│   ├── LocalConfig.java           router-side config interface (moved out of frontend-protocols)
│   ├── QdrantConfig / RerankerConfig / RetrieverConfig / DashboardProperties
│   ├── SpockWebConfig.java        Spock CORS origin + /chat redirect
│   ├── MealieHelperWebConfig.java /mealie redirect
│   ├── TomcatDirectoriesConfig.java  fixed Tomcat base/docbase dirs
│   ├── RequestLoggingFilter.java  inbound request logging filter
│   ├── RequestSizeFilter.java     413 for a body over router.max-request-bytes (64 MB)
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
│    CloudChatRequest/Response/Exception, CloudHttp → net.blantz:cloud-chat, ../cloud-chat)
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
│                                  GroqService / GeminiCloudService / AnthropicCloudService /
│                                  OpenRouterService, FusionRouteHandler / FusionPanel,
│                                  CloudPrompts, StreamAwait
├── skills/                        Agent Skills (see "Agent Skills" and "Plugins")
│   ├── SkillRegistry.java         @Component — loads skills, catalogue + activate_skill
│   └── override/                  permanent divergence from dev.langchain4j.skills.*
├── tools/                         RouterTool beans (one class per tool)
│   ├── GenerateImageTool.java / WebSearchTool.java / FetchPageTool.java / SearchCodeTool.java
│   ├── SearchReferenceTool.java   search_reference: asked for by name, results fenced as untrusted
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
reference, memory, tools, service, controller, wiring. Need a higher package's behaviour lower down? Add a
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
**`net.blantz:frontend-protocols:3.3.2-SNAPSHOT`** (`../frontend-protocols`, package `net.blantz.protocol`).
It is component-scanned via `scanBasePackages = {"net.blantz.airouter", "net.blantz.protocol"}`.
The external MCP client (`ExternalMcpRegistry`, `McpClientSupport`) lives in `net.blantz.mcpclient`.

## Build quality gates

Conventions come from the `net.blantz.app-conventions` plugin in `../build-logic`. `./gradlew check`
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
