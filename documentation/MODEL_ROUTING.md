# AI Router — Routing Reference

## Cluster topology

Source of truth: `~/git/ai/cluster-build/config/cluster.properties` (hosts, models per role,
`num_ctx`), referenced by `src/main/resources/backends.properties`. Values below were current on
2026-11-07.

| Node | IP | Port(s) | Role |
|---|---|---|---|
| Mac Studio M1 Ultra 128GB (defiant) | defiant.blantz.net (10.0.0.247) | :11434, :11435, :8090 | Router host; brainiac `gpt-oss:120b` + fast/RAG `qwen3.5:4b` (:11434); image `x/flux2-klein:4b` (:11435); reranker (:8090) |
| Mac Studio M1 Ultra 64GB | 10.0.1.246 | :11434 | Planner `qwen3.6:35b-mlx`, Coder `muse-glimmer-1.5:30b` |
| Mac Studio M2 Max | 10.0.1.247 | :11434, :9000 | Critic 1 + Critic 2 + vision `qwen3.6:35b-mlx`; Whisper (:9000) |
| Intel Mac Mini (mini3) | 10.0.1.248 | :8081, :8888 | ingest-watcher, SearXNG |
| Synology NAS | 10.0.0.254 | :6334 | Qdrant vector store (gRPC) |

Router runs on the M1 Ultra 128GB at **defiant.blantz.net:8080**.

---

## Agents

### FastAgent
- **Model:** `cluster.model.fast` (`role=fast`)
- **Purpose:** General-purpose chat, simple factual lookups, image generation requests, creative tasks
- **RAG:** none (RAG goes through RagAgent)
- **Memory:** MessageWindow — 40 messages (20 exchanges)
- **Activate:** model hint `fast`, `auto` → fast path, or any unrecognised model hint that classifies as simple

### StrongAgent
- **Model:** `cluster.model.brainiac` (`role=brainiac`); chain-of-thought on; can call `web_search` / `fetch_page`
- **Purpose:** Complex analysis, deep reasoning, multi-step explanations, comparisons, trade-off discussions
- **RAG:** `generalRetriever` (minScore=0.40, maxResults=20)
- **Memory:** TokenWindow — 8,192 tokens
- **Activate:** model hint `brainiac`, `auto` → brainiac path, or any model that classifies as complex

### PlannerAgent
- **Model:** `cluster.model.plan` (`role=plan`)
- **Directive:** `/think` — activates extended chain-of-thought reasoning before responding
- **Purpose:** High-level task decomposition, software architecture, numbered implementation plans. Does not write code — produces a plan only.
- **RAG:** `plannerRetriever` (minScore=0.40, maxResults=20)
- **Memory:** TokenWindow — 8,192 tokens
- **Activate:** model hint `planner` or `auto` → plan path

### CoderAgent
- **Model:** `cluster.model.code` (`role=code`)
- **Purpose:** Code generation, refactoring, debugging, implementation. Follows Java 21 / SOLID idioms by default; adapts to other languages on request.
- **RAG:** `coderRetriever` (minScore=0.40, maxResults=20)
- **Memory:** TokenWindow — 8,192 tokens
- **Activate:** model hint `coder` or `auto` → code path

### Critic1Agent (Correctness)
- **Model:** `cluster.model.critic` (`role=review`, first entry) — **parallel**, thinking off
- **Purpose:** Logic bugs, edge cases, null-pointer risks, incorrect input assumptions. Each issue rated critical / major / minor with a suggested fix.
- **Memory:** TokenWindow — 3,072 tokens
- **Activate:** model hint `review`, `critic`, or `auto` → review path (always runs in parallel with Critic2)

### Critic2Agent (Design & Security)
- **Model:** `cluster.model.critic` (`role=review`, second entry) — **parallel**, thinking off
- **Purpose:** SOLID/DRY/KISS violations, design patterns, security vulnerabilities (injection, XXE, etc.), performance, testability. Each issue rated critical / major / minor.
- **Memory:** TokenWindow — 3,072 tokens
- **Activate:** always paired with Critic1; both run concurrently, results merged into one response

### RagAgent
- **Model:** `cluster.model.fast` (`role=fast`, same as FastAgent); streams via `answerStream`
- **Purpose:** Document-grounded Q&A. Answers only from Qdrant-retrieved chunks; refuses to guess if the answer is not in the documents.
- **RAG:** `ragRetriever` (minScore=0.30, maxResults=20) — broadest settings to surface multi-chunk answers
- **Memory:** TokenWindow — 8,192 tokens
- **Activate:** model hint `rag`, `documents`, or `auto` → rag path

---

## Model hints (client-facing)

These are set as the model name in the client (OpenAI `model` field, Anthropic `model` field, Ollama `model` field).

| Model hint | Routes to | Notes |
|---|---|---|
| `auto` | Classifier → any agent | Recommended default for OpenWebUI |
| `fast` | FastAgent | Force fast path, no classification |
| `brainiac` | StrongAgent (or the `cluster.brainiac.provider` cloud provider) | Force brainiac path, no classification |
| `groq` / `gemini` / `anthropic` | That cloud provider | Direct cloud selection |
| `vision` | Vision backend | |
| `planner` | PlannerAgent | |
| `coder` | CoderAgent | |
| `critic` or `review` | Critic1 + Critic2 (parallel) | |
| `rag` or `documents` | RagAgent | |
| `claude-*` / `claude-sonnet-*` etc. | Auto-upgrade path | Claude Code self-identification; classified at runtime |
| Any Ollama model name a backend serves | Backend registry → that model's node | Direct model routing |
| `image` | FastAgent | FastAgent handles image keyword detection |
| Any unrecognised name | Auto-upgrade path | Classified; complex → brainiac, simple → Fast |

---

## Dispatch pipeline

Every request passes through these steps in order:

```
Incoming request
       │
       ▼
0. MCP tool detection
   └─ Prompt matches a tool predicate? → execute tool, narrate result via FastAgent
       │ no match
       ▼
1. Short alias lookup  (model hint → role)
   ├─ planner          → PlannerAgent
   ├─ coder            → CoderAgent
   ├─ critic/review    → Critic1 + Critic2 (parallel)
   ├─ rag/documents    → RagAgent
   ├─ brainiac         → StrongAgent (or cloud provider)
   ├─ vision           → vision backend
   ├─ groq/gemini/anthropic → that cloud provider
   ├─ fast             → skip to step 3 (no classification)
   └─ auto             → PromptClassifier → routeByCategory()
       │ no alias match
       ▼
2. Backend registry lookup  (dynamic model discovery)
   └─ Model found on a backend?
      ├─ Ollama + primary model → routeByCategory(backend.role)
      └─ Other → ProxyService.forward()
       │ not found / all failed
       ▼
3. Auto-upgrade fallback  (cluster.routing.auto-upgrade=true)
   └─ PromptClassifier
      ├─ brainiac → StrongAgent
      ├─ probe   → RagProbe: top-1 Qdrant score ≥ 0.60 → rag, else fast
      ├─ code    → CoderAgent
      ├─ plan    → PlannerAgent
      ├─ review  → Critic1 + Critic2
      ├─ rag     → RagAgent
      └─ fast    → FastAgent
```

---

## PromptClassifier — heuristic rules

The keyword classifier below is combined with the embedding-based `SemanticRouter` (default,
`cluster.routing.classifier=semantic`) and the RAG probe — see "Routing logic" in `../CLAUDE.md`
for the current rules; this table is the keyword layer and may lag `PromptClassifier`.

The classifier uses zero-latency keyword matching. Evaluation order matters — earlier categories win.

| Priority | Category | Triggers |
|---|---|---|
| 0 | fast | Prompt < 30 chars — always conversational |
| 1 | code | Keywords: "write a function", "implement", "fix this bug", "refactor", "unit test", "sql query", "regex for", fenced code block (` ``` `) |
| 2 | plan | Keywords: "design a", "architect", "implementation plan", "system design", "api design", "database schema", "class diagram" |
| 3 | review | Keywords: "review this code", "critique this", "find bugs", "code review", "security review", "analyze this code" |
| 4 | rag | Keywords: "according to", "what does the document", "from the knowledge base", "based on the document" |
| 5 | strong | Keywords: "explain the difference", "compare and contrast", "trade-off", "pros and cons", "analyse", "in detail", "deep dive", "which is better", "should i use" **or** prompt > 300 chars |
| 6 | probe | Keywords: "what is ", "what are ", "who is ", "how do i " — a factual question that may or may not be about the knowledge base; the RAG probe decides (`RagProbe`), and a miss goes to the fast model. Image generation keywords still go to fast |
| 7 | strong | Default — unknown prompts get the more capable model |

The classifier is consulted in two situations:
1. **`auto` model hint** — always classified
2. **FastAgent fallback** — any model hint that reaches step 3 (e.g. `claude-sonnet-5-5`, unknown models)

Explicit specialist aliases bypass the classifier entirely.

---

## RAG — content retrievers

All retrievers query Qdrant on the NAS (`cluster.qdrant.host`, gRPC port 6334), collection `documents_v2` (384-dim cosine, AllMiniLM-L6-v2).

| Retriever | Used by | minScore | maxResults | Rationale |
|---|---|---|---|---|
| `plannerRetriever` | PlannerAgent | 0.40 | 20 | Broad context for architectural decisions |
| `coderRetriever` | CoderAgent | 0.40 | 20 | High precision — near-misses produce wrong code |
| `ragRetriever` | RagAgent | 0.30 | 20 | Widest net — synthesises multi-chunk answers |
| `generalRetriever` | StrongAgent | 0.40 | 20 | General context for brainiac answers |

All retrievers feed candidates to the cross-encoder reranker (`bge-reranker-v2-m3`, the `reranker` service on defiant, `cluster.reranker.url`). Chunks scoring below `cluster.reranker.min-score=0.7` are dropped before the model sees them.

---

## Chat memory

| Agent | Type | Limit |
|---|---|---|
| PlannerAgent | TokenWindow | 8,192 tokens |
| CoderAgent | TokenWindow | 8,192 tokens |
| Critic1Agent | TokenWindow | 3,072 tokens |
| Critic2Agent | TokenWindow | 3,072 tokens |
| RagAgent | TokenWindow | 8,192 tokens |
| FastAgent | MessageWindow | 40 messages (20 exchanges) |
| StrongAgent | TokenWindow | 8,192 tokens |

Limits are in `memory.properties`.

Sessions expire after **30 minutes** of idle time.

Session ID source by client:

| Client | Session ID |
|---|---|
| OpenWebUI | `id` field in request body |
| Claude Code | SHA-256 of API key + hour bucket |
| React / React Native | `X-Session-Id` request header |
| Continue.dev, Spock, other OpenAI clients without an id | `openai:` + SHA-256 of client IP + first user message |
| Gemini CLI | Scorer sessions use `{id}:scorer` suffix |

---

## Client configuration

**Claude Code:**
```bash
export ANTHROPIC_BASE_URL=http://defiant.blantz.net:8080
export ANTHROPIC_API_KEY=local
export ANTHROPIC_MODEL=claude-sonnet-5-5  # any claude-* → auto-upgrade path
```

**OpenWebUI:** Ollama Base URL `http://defiant.blantz.net:8080`, default model `auto`

**Continue.dev** (`~/.continue/config.json`):
```json
{ "models": [{ "provider": "openai", "model": "auto", "apiBase": "http://defiant.blantz.net:8080/v1", "apiKey": "local" }] }
```

**Ollama CLI:**
```bash
OLLAMA_HOST=defiant.blantz.net:8080 ollama run auto
```

**React:**
```js
const client = new OpenAI({ baseURL: 'http://defiant.blantz.net:8080/v1', apiKey: 'local', dangerouslyAllowBrowser: true });
```

---

## Key properties

| Property | Default | Purpose |
|---|---|---|
| `cluster.routing.auto-upgrade` | `true` | Classify prompts falling through to FastAgent; upgrade complex ones to StrongAgent |
| `cluster.image.enhance-prompt` | `true` | Enrich image prompts via the fast model (SCS system prompt) before sending to Flux |
| `ollama.fallback-category` | `brainiac` | Category used when Ollama clients can't set a model (e.g. Reins for iPad) |
| `ollama.stream.num-ctx` | `${cluster.num-ctx.fast}` (16384) | Context window for direct Ollama stream path; must equal the fast backend's `num-ctx` |
| `ollama.stream.max-turns` | `30` | Conversation turns sent per request on the stream path |
| `backends.refresh-interval-ms` | `300000` | How often the backend registry re-discovers models (5 min) |
