# AI Router — Routing Reference

## Cluster topology

| Node | IP | Ollama port | Role |
|---|---|---|---|
| Mac Studio M1 Ultra 64GB | 10.0.1.246 | :11434 | Strong, Planner, Coder (primary inference) |
| Mac Studio M2 Max | 10.0.1.247 | :11434 | Critic 1 + Critic 2 (code review) |
| Mac Studio M1 Ultra 128GB | defiant.blantz.net | :11434, :11435 | Fast/RAG and strong (:11434), image generation (:11435), router host |
| Intel Mac Mini #1 | 10.0.1.252 | — | Ingest pipeline, TEI reranker (:8090), SearXNG (:8888) |
| Synology NAS | 10.0.0.254 | :6334 | Qdrant vector store (gRPC) |

Router runs on the M1 Ultra 128GB at **defiant.blantz.net:8080**.

---

## Agents

### FastAgent
- **Model:** qwen3.5:4b — M1 Ultra 128GB (defiant.blantz.net:11434)
- **Purpose:** General-purpose chat, simple factual lookups, image generation requests, creative tasks
- **RAG:** `generalRetriever` (minScore=0.25, maxResults=5)
- **Memory:** MessageWindow — 40 messages (20 exchanges)
- **Activate:** model hint `fast`, `auto` → fast path, or any unrecognised model hint that classifies as simple

### StrongAgent
- **Model:** qwen3:32b — Mac Studio M1 Ultra 64GB (10.0.1.246:11434)
- **Directive:** `/no_think` — direct, fast responses without chain-of-thought output
- **Purpose:** Complex analysis, deep reasoning, multi-step explanations, comparisons, trade-off discussions
- **RAG:** `generalRetriever` (minScore=0.25, maxResults=20)
- **Memory:** MessageWindow — 40 messages
- **Activate:** model hint `strong`, `auto` → strong path, or any model that classifies as complex

### PlannerAgent
- **Model:** qwen3:32b — Mac Studio M1 Ultra 64GB (10.0.1.246:11434)
- **Directive:** `/think` — activates extended chain-of-thought reasoning before responding
- **Purpose:** High-level task decomposition, software architecture, numbered implementation plans. Does not write code — produces a plan only.
- **RAG:** `plannerRetriever` (minScore=0.40, maxResults=20)
- **Memory:** TokenWindow — 16,384 tokens
- **Activate:** model hint `planner` or `auto` → plan path

### CoderAgent
- **Model:** qwen3.8:27b-mlx — Mac Studio M1 Ultra 64GB (10.0.1.246:11434)
- **Purpose:** Code generation, refactoring, debugging, implementation. Follows Java 21 / SOLID idioms by default; adapts to other languages on request.
- **RAG:** `coderRetriever` (minScore=0.40, maxResults=20)
- **Memory:** TokenWindow — 16,384 tokens
- **Activate:** model hint `coder`, `code`, or `auto` → code path

### Critic1Agent (Correctness)
- **Model:** qwen2.5:32b — Mac Studio M2 Max (10.0.1.247:11434) — **parallel**
- **Purpose:** Logic bugs, edge cases, null-pointer risks, incorrect input assumptions. Each issue rated critical / major / minor with a suggested fix.
- **Memory:** TokenWindow — 16,384 tokens
- **Activate:** model hint `review`, `critic`, or `auto` → review path (always runs in parallel with Critic2)

### Critic2Agent (Design & Security)
- **Model:** qwen2.5:32b — Mac Studio M2 Max (10.0.1.247:11434) — **parallel**
- **Purpose:** SOLID/DRY/KISS violations, design patterns, security vulnerabilities (injection, XXE, etc.), performance, testability. Each issue rated critical / major / minor.
- **Memory:** TokenWindow — 16,384 tokens
- **Activate:** always paired with Critic1; both run concurrently, results merged into one response

### RagAgent
- **Model:** qwen3.5:4b — M1 Ultra 128GB (defiant.blantz.net:11434)
- **Purpose:** Document-grounded Q&A. Answers only from Qdrant-retrieved chunks; refuses to guess if the answer is not in the documents.
- **RAG:** `ragRetriever` (minScore=0.30, maxResults=8) — broadest settings to surface multi-chunk answers
- **Memory:** TokenWindow — 16,384 tokens
- **Activate:** model hint `rag`, `documents`, or `auto` → rag path

---

## Model hints (client-facing)

These are set as the model name in the client (OpenAI `model` field, Anthropic `model` field, Ollama `model` field).

| Model hint | Routes to | Notes |i
|---|---|---|
| `auto` | Classifier → any agent | Recommended default for OpenWebUI |
| `fast` | FastAgent | Force fast path, no classification |
| `strong` | StrongAgent | Force strong path, no classification |
| `planner` or `plan` | PlannerAgent | |
| `coder` or `code` | CoderAgent | |
| `critic` or `review` | Critic1 + Critic2 (parallel) | |
| `rag` or `documents` | RagAgent | |
| `claude-*` / `claude-sonnet-*` etc. | Auto-upgrade path | Claude Code self-identification; classified at runtime |
| Any Ollama model name (e.g. `llama3.2`) | Backend registry → that model's node | Direct model routing |
| `image` | FastAgent | FastAgent handles image keyword detection |
| Any unrecognised name | Auto-upgrade path | Classified; complex → Strong, simple → Fast |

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
   ├─ planner/plan     → PlannerAgent
   ├─ coder/code       → CoderAgent
   ├─ critic/review    → Critic1 + Critic2 (parallel)
   ├─ rag/documents    → RagAgent
   ├─ strong           → StrongAgent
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
      ├─ strong  → StrongAgent
      ├─ code    → CoderAgent
      ├─ plan    → PlannerAgent
      ├─ review  → Critic1 + Critic2
      ├─ rag     → RagAgent
      └─ fast    → FastAgent
```

---

## PromptClassifier — heuristic rules

The classifier uses zero-latency keyword matching. Evaluation order matters — earlier categories win.

| Priority | Category | Triggers |
|---|---|---|
| 0 | fast | Prompt < 30 chars — always conversational |
| 1 | code | Keywords: "write a function", "implement", "fix this bug", "refactor", "unit test", "sql query", "regex for", fenced code block (` ``` `) |
| 2 | plan | Keywords: "design a", "architect", "implementation plan", "system design", "api design", "database schema", "class diagram" |
| 3 | review | Keywords: "review this code", "critique this", "find bugs", "code review", "security review", "analyze this code" |
| 4 | rag | Keywords: "according to", "what does the document", "from the knowledge base", "based on the document" |
| 5 | strong | Keywords: "explain the difference", "compare and contrast", "trade-off", "pros and cons", "analyse", "in detail", "deep dive", "which is better", "should i use" **or** prompt > 300 chars |
| 6 | fast | Keywords: "what is ", "what are ", "who is ", "how do i ", image generation keywords |
| 7 | strong | Default — unknown prompts get the more capable model |

The classifier is consulted in two situations:
1. **`auto` model hint** — always classified
2. **FastAgent fallback** — any model hint that reaches step 3 (e.g. `claude-sonnet-5-5`, unknown models)

Explicit specialist aliases bypass the classifier entirely.

---

## RAG — content retrievers

All retrievers query Qdrant at `10.0.0.254:6334` (gRPC), collection `documents_v2` (384-dim cosine, AllMiniLM-L6-v2).

| Retriever | Used by | minScore | maxResults | Rationale |
|---|---|---|---|---|
| `plannerRetriever` | PlannerAgent | 0.40 | 20 | Broad context for architectural decisions |
| `coderRetriever` | CoderAgent | 0.40 | 20 | High precision — near-misses produce wrong code |
| `ragRetriever` | RagAgent | 0.30 | 20 | Widest net — synthesises multi-chunk answers |
| `generalRetriever` | FastAgent, StrongAgent | 0.25 | 20 | Loose — adds context without forcing relevance |

All retrievers feed candidates to the TEI cross-encoder reranker (`bge-reranker-v2-m3` on Intel Mini #1, `10.0.1.252:8090`). Chunks scoring below `cluster.reranker.min-score=0.7` are dropped before the model sees them.

---

## Chat memory

| Agent | Type | Limit |
|---|---|---|
| PlannerAgent | TokenWindow | 16,384 tokens |
| CoderAgent | TokenWindow | 16,384 tokens |
| Critic1Agent | TokenWindow | 16,384 tokens |
| Critic2Agent | TokenWindow | 16,384 tokens |
| RagAgent | TokenWindow | 16,384 tokens |
| FastAgent | MessageWindow | 40 messages (20 exchanges) |
| StrongAgent | MessageWindow | 40 messages |

Sessions expire after **30 minutes** of idle time.

Session ID source by client:

| Client | Session ID |
|---|---|
| OpenWebUI | `id` field in request body |
| Claude Code | SHA-256 of API key + hour bucket |
| React / React Native | `X-Session-Id` request header |
| Continue.dev | `null` — sends full history inline |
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
| `cluster.image.enhance-prompt` | `true` | Enrich image prompts via qwen3.5:4b (SCS system prompt) before sending to Flux |
| `ollama.fallback-category` | `strong` | Category used when Ollama clients can't set a model (e.g. Reins for iPad) |
| `ollama.stream.num-ctx` | `32768` | Context window for direct Ollama stream path |
| `ollama.stream.max-turns` | `30` | Conversation turns sent per request on the stream path |
| `backends.refresh-interval-ms` | `300000` | How often the backend registry re-discovers models (5 min) |
