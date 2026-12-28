# AI Agentic Router
*Overview. Current hosts and models: `~/git/ai/cluster-build/config/cluster.properties` (the values below were current on 2026-11-07).*

## Overview

The AI Agentic Router is a self-hosted Spring Boot service that acts as the single AI endpoint for an entire LAN. Clients connect to it exactly as they would connect to OpenAI, Anthropic, Ollama, or Gemini — no client changes required. Behind that single address, the router dispatches requests to a cluster of local Apple Silicon inference nodes, a vector database, a suite of specialist AI agents, and a set of MCP tools that give Claude Code and other agentic clients access to code review, image generation, web search, and git-aware code operations.

The guiding design principle is that **clients stay dumb and the router stays smart.** A chat client, an IDE plugin, and a CLI agent all connect to the same URL with the same API key. The router classifies the request, selects the right agent and model, manages memory and RAG context, and returns results in whatever wire format the client speaks.

The router runs on the M1 Ultra 128GB Mac Studio (`defiant.blantz.net:8080`) and is always on. Inference is distributed across a cluster of Apple Silicon Mac Studios; supporting services run on an Intel Mac Mini (mini3) and a Synology NAS. Cloud backends (OpenAI, Anthropic, Gemini) can be added as additional routing targets and are reached through the same proxy layer.

---

## Frontend: Protocol Compatibility & MCP

The router accepts four wire formats simultaneously on the same port. No configuration or routing prefix is needed — the controller layer detects the format from the request path and shape.

| Protocol | Endpoint(s) | Clients |
|---|---|---|
| **Anthropic** | `/v1/messages`, `/v1/messages/count_tokens` | Claude Code, custom apps |
| **OpenAI** | `/v1/chat/completions`, `/v1/models` | Continue.dev, React apps, anything OpenAI-compatible |
| **Ollama** | `/api/chat`, `/api/generate`, `/api/tags`, `/api/version` | OpenWebUI, Ollama CLI |
| **Gemini** | `/v1beta/models/{model}:generateContent` (sync + SSE) | Gemini clients |
| **MCP** | `/mcp` (JSON-RPC 2.0) | Claude Code tool calls |

Streaming (`text/event-stream` SSE) is supported on all formats. Claude Code's injected `<system-reminder>` metadata is stripped before prompts reach any model, preventing prompt bloat. A cluster dashboard is served at `/`.

The MCP endpoint exposes the router's full tool suite to any MCP-capable client. Tools are advertised under the server name `private-cluster`; from the client's perspective they appear identically to built-in tools. External MCP servers (such as the git-agent service) are imported at startup and their tools surfaced through the same endpoint, so clients see one unified tool list regardless of where the tool is implemented.

---

## Backend: Models & Services

The router maintains a live registry of all configured backends, discovered at startup and refreshed every five minutes (or on demand via `POST /api/admin/refresh`). Backends can be Ollama nodes, cloud providers, or any OpenAI-compatible endpoint.

**Current cluster nodes:**

| Node | Role | Models |
|---|---|---|
| Mac Studio M1 Ultra 128GB (defiant.blantz.net, 10.0.0.247) | Router host, brainiac/strong, fast chat + RAG, image generation (:11435), reranker (:8090) | `gpt-oss:120b`, `qwen3.5:4b`, `x/flux2-klein:4b`, `bge-reranker-v2-m3` |
| Mac Studio M1 Ultra 64GB (10.0.1.246) | Planning, coding | `qwen3.6:35b-mlx` (plan), `muse-glimmer-1.5:30b` (code) |
| Mac Studio M2 Max (10.0.1.247) | Code review critics, vision, Whisper | `qwen3.6:35b-mlx` (Critic 1 + Critic 2 + vision) |
| Intel Mac Mini (mini3, 10.0.1.248) | RAG ingest, SearXNG | ingest-watcher (:8081), SearXNG (:8888) |
| Synology NAS (10.0.0.254) | Vector store | Qdrant (gRPC port 6334) |

Failover iterates the ordered candidate list and marks failing backends unhealthy automatically. Cloud backends can be appended to the same registry and are proxied transparently.

---

## Agentic Services & Tools

This is where the router goes beyond a simple proxy. Requests are classified and dispatched to specialist agents, each with its own model, memory, and optionally a RAG retriever. MCP tools extend agent capabilities to code operations, image generation, web search, and git-aware workflows that write results back to branches.

### Routing & Classification

Every request passes through a multi-step routing strategy:

1. **MCP tool detection** — checked first across all protocols. If the prompt matches a registered tool's detection predicate, the router emits a synthetic `tool_use` response so Claude Code calls `/mcp` correctly, even when the underlying model doesn't natively support Anthropic tool-use format.
2. **Role alias** — nine short names (`brainiac`, `planner`, `coder`, `critic`, `review`, `rag`, `documents`, `fast`, `auto`) map directly to an agent category.
3. **Dynamic model lookup** — if the requested model name matches a backend in the registry, it routes there directly.
4. **Auto-classification** — unmatched requests (including Claude Code's own `claude-*` model strings) go to the `PromptClassifier`, which inspects the prompt and selects the best agent. When `auto-upgrade` is enabled (the default), simple queries go to FastAgent; complex or code-related prompts are upgraded to StrongAgent, CoderAgent, or PlannerAgent automatically.

### Agents

Each agent is a LangChain4j `@AiService` wired to a specific model, memory store, and optional RAG retriever. Per-session memory uses a 30-minute idle eviction window; all agents maintain independent session histories.

**FastAgent** — the always-on workhorse for general chat and quick queries. Runs the fast model (`role=fast`) with thinking disabled. Message-window memory (40 messages). Serves the majority of routine traffic including OpenWebUI sessions. Its system prompt carries a catalogue of available Agent Skills (the `activate_skill` tool itself is MCP-only).

**StrongAgent** — high-capability reasoning for complex questions, analysis, and anything the classifier deems non-trivial. Runs the brainiac model (`role=brainiac`) with chain-of-thought reasoning; can call `web_search` and `fetch_page` itself. Token-window memory (8 192 tokens). Also wired to a general-purpose RAG retriever so relevant documentation surfaces automatically. `cluster.brainiac.provider` can send brainiac to a cloud provider instead.

**PlannerAgent** — architectural planning and multi-step breakdown. Runs the plan model (`role=plan`) with a `/think` directive, activating extended chain-of-thought reasoning before responding. Outputs numbered implementation plans rather than prose. Wired to a RAG retriever with a lower similarity threshold than other agents to surface broader context.

**CoderAgent** — code generation and implementation. Runs the code model (`role=code`), with thinking disabled; wired to RAG so existing codebase context informs generated code. Used as the Coder stage in all multi-agent pipelines.

**Critic1Agent / Critic2Agent** — parallel code review. Both run the critic model (`role=review`) with thinking disabled. Critic 1 reviews for correctness, logic errors, edge cases, and null risks. Critic 2 reviews for design quality, SOLID/DRY violations, security, and performance. Always invoked in parallel; results are independent.

**RagAgent** — document retrieval and Q&A over the Qdrant vector store. Runs the fast model with the lowest Qdrant minimum-score threshold (0.30) and a result count of 20 (the highest of any agent), maximising recall before the cross-encoder reranker filters for true relevance. Invoked when the prompt is explicitly document or knowledge-base oriented.

### MCP Tools

Tools are callable by any MCP client (Claude Code, or any other MCP-capable application). They appear under the `private-cluster` server name. All tool calls bypass the model routing layer — the router handles them directly.

---

#### Code Tools

> These pipelines are git-agent's MCP tools now (see `~/git/ai/git-agent`); the router's own copies
> were removed. The router connects to git-agent through `mcp.http.servers[0]` in
> `mcp.properties` (currently `enabled=false`). The descriptions below are kept for reference.

**`review_file`** — reads a file from the local filesystem (path as input), passes it to CoderAgent for a full revised version, runs the diff through Critic 1 and Critic 2 in parallel, and returns a Markdown report with the diff and both critic assessments. Replaces the need to paste file content manually into a chat session.

**`review_directory`** *(pending git-agent deployment)* — same pipeline as `review_file` but walks a directory tree, chunks source files by package, and runs the full Coder + dual-Critic pipeline on each chunk. Returns a consolidated review report across all files. Will be superseded by the git-agent `deep_code_review` tool, which operates on a git ref (file, directory, or whole repo) rather than a local filesystem path.

**`deep_code_review`** — takes raw code text and runs it through CoderAgent for improvement suggestions, then both Critics for parallel review. Lighter-weight than `review_file` — useful when you have code in a chat context rather than a file path.

**`generate_with_plan`** — multi-agent code generation pipeline. Takes a plain-English description, runs it through PlannerAgent to produce a numbered implementation plan, passes the plan to CoderAgent to generate the code, then runs both Critics in parallel. Returns the plan, the generated code, and the critic reports.

---

#### Git-Aware Code Tools (git-agent service)

An upgrade to the file-based tools above. These accept a git reference (`repo:branch:filepath`) instead of a local path, check out a real worktree from the local git server, and write results back to proposal branches rather than returning raw text. All tools follow a **propose-don't-commit-to-source** model: changes land on a `git-agent/{tool}/{branch}/{timestamp}` branch that the user merges or discards with a single git command.

**`review_file` (git ref)** — checks out the file from git, produces a revised version via CoderAgent, diffs against the original, runs dual Critics on the diff.

**`add_unit_tests`** — generates complete JUnit 5 test classes and commits them to a proposal branch. Accepts a git ref pointing to a single `.java` file, a directory (tests generated for all source files found), or a whole repo (`repo:branch` with no path, which walks `src/main/java/`). Skips files that already have a corresponding test class.

**`fix_issue`** — applies a described fix to a file (plain-English description as a second parameter) and commits the result to a proposal branch.

**`document_file`** — generates or updates Javadoc for a single file or every `.java` file under a directory, committed as one proposal branch.

**`deep_code_review` (git ref)** — walks a file, directory, or entire repo branch, running the full Coder + dual-Critic pipeline per file. No write-back; returns a comprehensive Markdown report. Scales to whole-project review without context-window chunking limits.

**`generate_with_plan` (git ref)** — multi-stage planning and generation pipeline with results committed to a proposal branch. Accepts a target filepath to create or replace.

The pipeline runs in four stages: (1) PlannerAgent produces a numbered implementation plan; (2) a plan sanity check verifies the plan fully covers the original request, with one revision pass back to the planner if gaps are found; (3) CoderAgent implements the final plan and both Critics review the diff in parallel; (4) an Acceptance Agent (StrongAgent in reasoning mode) reviews the original description, the plan, the diff, and the critic findings — it classifies critic findings as blockers vs. suggestions and returns a verdict of ACCEPT or REWORK. On REWORK, a synthesised, actionable feedback prompt goes back to the Coder (up to two retries). On ACCEPT, or when retries are exhausted, the best result is committed to the proposal branch.

```
Description
    │
    ▼
[Stage 1] Planner (/think)
    │
    ▼ plan
[Stage 2] Plan Sanity Check
    ├── APPROVED  ──────────────────────────────────────────┐
    └── GAPS FOUND → Planner revision (once) ──────────────┤
                                                            ▼ final plan
                                          [Stage 3] Coder  ◄──────────────────────┐
                                                    │                              │
                                                    ▼ diff                         │
                                          Critics (parallel)                       │
                                                    │                              │ synthesised
                                                    ▼ findings                     │ feedback
                                          [Stage 4] Acceptance Agent               │ (max 2 retries)
                                                    ├── ACCEPT → commit            │
                                                    └── REWORK ────────────────────┘
                                                               (on retry exhaustion: commit best + warning)
```

---

#### Image Tools

**`generate_image`** — generates an image from a text prompt. Before sending to the image model, the prompt is enriched via a Subject-Context-Style (SCS) enhancement pass through FastAgent to produce a detailed, structured description. The enriched prompt is sent to the image model (`x/flux2-klein:4b`) on the image-only Ollama on defiant (:11435); the result is saved as a PNG and returned as an HTTP URL (`http://defiant.blantz.net:8080/images/{uuid}.png`).

**`describe_image`** *(pending implementation)* — accepts an image URL (`http://`, `https://`, or `file://` for files already on the router host) and returns a text description (originally planned with `moondream2`; a `vision` backend now exists on the M2 Max). Useful for OCR, screenshot analysis, diagram reading, and sanity-checking generated images.

**`generate_described_image`** *(pending implementation)* — runs `generate_image` followed immediately by `describe_image` in a single tool call. Returns both the image URL and a description of what was generated.

---

#### Search & Information Tools

**`web_search`** — accepts a search query, calls the self-hosted SearXNG instance on mini3 (`cluster.searxng.url`), and returns the top five results as Markdown with titles, URLs, and snippets. Intentionally does not match weather or forecast prompts — those fall through to the external `get_weather_forecast` tool.

**`get_weather_forecast`** — provided by the bundled `mcpsample` subprocess (launched at router startup over stdio). Returns a structured weather forecast for a given location. Results are passed through a narration step (FastAgent) before being returned, so the output is conversational rather than raw JSON.

**`fetch_page`** — fetches a web page by URL and returns its main readable text. Like `web_search`, StrongAgent can also call it directly.

**`activate_skill`** — returns the full instruction body of a named Agent Skill loaded from the router's classpath (`src/main/resources/skills/`). Allows Claude Code to load a skill's prompt on demand without it being baked into every system message.

---

### Agent Skills

Agent Skills are instruction bundles (YAML front matter + Markdown body) dropped into `src/main/resources/skills/<name>/SKILL.md`. At startup, the router loads all skills and injects a catalogue (name + description for each) into the FastAgent system prompt, and registers an `activate_skill` MCP tool. When Claude Code (or another client) calls `activate_skill` with a skill name, the full instructions are returned and can be applied to the current session. Skills that don't apply go dormant with no overhead.

---

### RAG Pipeline

PlannerAgent, CoderAgent, StrongAgent, and RagAgent each have a `ContentRetriever` wired at startup. Retrieval runs in two stages:

**Stage 1 — Bi-encoder (Qdrant):** the current user message is embedded with `AllMiniLmL6V2` (384-dim ONNX model bundled in the router JAR) and used to search the Qdrant vector store on the NAS. Up to 20 candidate chunks that exceed a per-agent cosine similarity threshold are returned. This is fast but imprecise — a collection dominated by a few topics can return plausible-looking chunks that are topically wrong.

**Stage 2 — Cross-encoder reranker:** the 20 candidates are passed to `bge-reranker-v2-m3` in the `reranker` service (TEI-compatible `/rerank`, on defiant's GPU, `cluster.reranker.url`). Unlike a bi-encoder, the cross-encoder scores each query–chunk pair jointly, producing true relevance probabilities rather than geometric proximity. Chunks scoring below `cluster.reranker.min-score` (0.7) are dropped. When all chunks are filtered out, the agent receives no RAG context (RagAgent is told no document matched) and answers from its training weights — correct behaviour when the collection holds nothing relevant to the query (e.g. "Flash TV series" against a collection that only contains Star Trek and Star Wars content).

The two-stage design keeps Qdrant search fast while adding a precise relevance gate that eliminates the false-positive injection that a bi-encoder alone cannot prevent.

Per-agent minimum similarity scores and result counts are tuned independently:

| Agent | Qdrant minScore | maxResults | Reranker minScore |
|-------|-----------------|------------|-------------------|
| PlannerAgent | 0.40 | 20 | 0.7 |
| CoderAgent   | 0.40 | 20 | 0.7 |
| RagAgent     | 0.30 | 20 | 0.7 |
| StrongAgent  | 0.40 | 20 | 0.7 |

Document ingestion runs as a separate pipeline (ingest-watcher on mini3) and writes vectors into the `documents_v2` Qdrant collection. The router consumes them read-only. Reranking can be disabled without a code change via `cluster.reranker.enabled=false` in `reranker.properties`.
