# Private AI Cluster — LangChain4j Router

Spring Boot 3.5.3 application that acts as the single entry point for all AI clients on the LAN.
Accepts OpenAI, Anthropic, Ollama, and Gemini wire formats; routes to the correct LangChain4j
agent on the correct cluster node (or proxies to a cloud backend); exposes MCP tools via the
`com.lantz:mcpserver` library.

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

On **JDK 26+** only, `run.sh` also adds `--enable-final-field-mutation=ALL-UNNAMED` (detected at
launch via `java -XshowSettings:properties`, so it's a no-op and safe to leave in on JDK 21).
Jackson reflectively mutates the final `jsonrpc` field on `dev.langchain4j.mcp.protocol.
McpJsonRpcMessage` when deserializing (no matching `@JsonCreator`), which JDK 26 warns about
under [JEP 500](https://openjdk.org/jeps/500) and will eventually block outright. This is a
langchain4j-mcp issue, not ours — the flag is a stopgap, not a fix; watch upstream for a real fix
(a constructor-based deserializer) before it becomes a hard error in a later JDK.

Deploy to server: `./deploy.sh`. On the router host the app runs as the launchd daemon
`deploy/com.lantz.ai-router.plist` (one-time install steps are in its header); deploy copies the
jar and `kickstart`s it. Do **not** start it with `ssh host ./run.sh` — macOS Local Network privacy
drops the JVM's LAN connections ("No route to host", kernel log `tcp drop ... reason: NECP`) once
the ssh session that launched it logs out, while loopback and internet traffic keep working.

Override properties at runtime without rebuilding:
```bash
./run.sh --server.port=9090 --langchain4j.ollama.chat-model.model-name=llama3.1:8b
```

## Cluster topology

Topology is **property-driven** via the `backends[*]` block in `application.properties` (one
entry per backend, in failover-priority order). `BackendRegistry` discovers each node's live
models at startup and re-discovers every `backends.refresh-interval-ms` (default 5 min), or
immediately via `POST /api/admin/refresh`. Current entries:

| id                | Agent role | default-model       | Node                       | url              |
|-------------------|------------|---------------------|----------------------------|------------------|
| ultra-strong      | brainiac   | gpt-oss:120b        | Mac Studio M1 Ultra 128GB  | defiant.blantz.net:11434 |
| ultra-plan        | plan       | qwen3.6:35b-mlx     | Mac Studio M1 Ultra 64GB   | 10.0.1.246:11434 |
| ultra-code        | code       | qwen3.8:27b-mlx     | Mac Studio M1 Ultra 64GB   | 10.0.1.246:11434 |
| macstudio-critic1 | review     | qwen3.6:35b-mlx     | Mac Studio M2 Max          | 10.0.1.247:11434 |
| macstudio-critic2 | review     | qwen3.6:35b-mlx     | Mac Studio M2 Max          | 10.0.1.247:11434 |
| ultra-fast        | fast       | qwen3.5:4b          | Mac Studio M1 Ultra 128GB  | defiant.blantz.net:11434 |
| m2max-vision      | vision     | qwen3.6:35b-mlx     | Mac Studio M2 Max          | 10.0.1.247:11434 |

`ultra-strong` (`brainiac`/StrongAgent) runs on a dedicated second M1 Ultra (128GB, defiant.blantz.net,
this machine) on `gpt-oss:120b` — split off from the original 64GB Ultra so StrongAgent's
tool-calling traffic no longer queues behind Plan/Code on the same GPU. The old `ultra-strong`
entry (64GB Ultra, `qwen3.6:35b-mlx`) is kept commented out in `backends.properties` as a cold
fallback. See `documentation/pending/cluster-m1-ultra2-128gb-strong-dedication.md` for the full
migration rationale.

`ultra-plan`/`ultra-code` stay on the original 64GB Ultra (10.0.1.246) and moved from `qwen3:32b`
to `qwen3.6:35b-mlx` (MLX-quantized, MoE/A3B architecture — ~3B active params per token) once
Ollama's native MLX backend was enabled. Manually validated against the prior model before the
swap.

`macstudio-critic1`/`macstudio-critic2` similarly moved from `qwen2.5:32b` to `qwen3.6:35b-mlx`.
This node is the 32GB M2 Max config — noticeably less memory headroom than the 64GB Ultra. The
`m2max-vision` role moved from `qwen2.5vl:7b` to the same `qwen3.6:35b-mlx` (native vision) on
2026-10-23: the two models did not fit together, and loading qwen2.5vl evicted the critics' model.
Vision requests now share the critics' loaded model, so an image request can queue behind a review,
and the passthrough sends `reasoning_effort: "none"` (Ollama's OpenAI endpoint ignores
`think: false`). The four critic beans set `.think(false)` (2026-10-23): with thinking on,
qwen3.6 spent the whole numPredict=2048 budget reasoning and every review came back empty. See
`documentation/pending/cluster-m1-ultra2-128gb-strong-dedication.md` for the reasoning behind the
critic swap and its fallback option (reverting to `qwen2.5:32b`).

Image generation uses `x/flux2-klein:4b` on a separate image-only Ollama 0.32.5 instance on the
128GB M1 Ultra (`defiant.blantz.net:11435`, `cluster.image.*`) — see "Image prompt enhancement" below.
Cloud backends (OpenAI/Anthropic/Gemini) can be appended as additional `backends[*]` entries and
are reached via `ProxyService`. The router itself runs on the M1 Ultra 128GB at **defiant.blantz.net:8080**,
installed in `~/router` (moved from the M4 Mini, `shuttle`/10.0.1.251, on 2026-10-27 — that machine
is now a dedicated ChannelsDVR server). The fast model shares this machine's main Ollama (:11434)
with `ultra-strong`'s gpt-oss:120b; Flux runs on the same machine's :11435 instance.

## API endpoints

| Path                   | Method | Format              | Client           |
|------------------------|--------|---------------------|------------------|
| `/v1/messages`         | POST   | Anthropic           | Claude Code (stream:true supported) |
| `/v1/messages/count_tokens` | POST | Anthropic        | Token-count endpoint (from `frontend-protocols`) |
| `/v1/chat/completions` | POST   | OpenAI              | Continue.dev, React apps |
| `/v1/models`           | GET    | OpenAI              | Model enumeration |
| `/v1beta/models/{model}:generateContent`       | POST | Gemini | Synchronous generation |
| `/v1beta/models/{model}:streamGenerateContent` | POST | Gemini | Streaming generation (SSE) |
| `/api/chat`            | POST   | Ollama              | OpenWebUI, Ollama CLI, Reins |
| `/api/generate`        | POST   | Ollama              | Ollama CLI text generation |
| `/api/tags`            | GET    | Ollama              | Model list (OpenWebUI, Ollama CLI) |
| `/api/version`         | GET    | Ollama              | Version handshake |
| `/mcp`                 | POST   | MCP JSON-RPC 2.0    | Claude Code MCP tools |
| `/mcp`                 | GET    | —                   | Returns 405 (no SSE stream) |
| `/images/{filename}`   | GET    | PNG                 | Serve generated images |
| `/api/status`          | GET    | JSON                | Dashboard health proxy |
| `/api/admin/refresh`   | POST   | JSON                | Force BackendRegistry model re-discovery |
| `/api/admin/health`    | GET    | JSON                | Per-backend health status |
| `/`                    | GET    | HTML                | Cluster dashboard |
| `/actuator/health`     | GET    | Spring              | Health check     |

## Routing logic

`ClusterService.dispatch()` (the `DispatchService` impl) uses a multi-step strategy:

**Step 0 — MCP tool detection.** Checked first across all protocols (`mcpTools.findMcpTool()`)
so tool invocations are handled before any model routing. Scorer sessions (`:scorer` suffix)
are excluded.

**Step 1 — Short role aliases.** A static map (`SHORT_ALIASES`) of nine names —
`planner`/`coder`/`critic`/`review`/`rag`/`documents`/`brainiac`/`fast`/`auto` — maps a model hint
directly to a routing category. `auto` invokes the `PromptClassifier` to pick the route.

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
parallel, `rag` → RagAgent, `brainiac` → StrongAgent, anything else → FastAgent.

> **`StrongAgent` is wired to `strongModel` (`gpt-oss:120b` on Mac Studio M1 Ultra 128GB, defiant.blantz.net).**
> Chain-of-thought reasoning is enabled (no `/no_think` directive). Uncertain claims are
> self-qualified in the response, and a lightweight verification pass via FastAgent runs after
> each StrongAgent response (controlled by `cluster.routing.verify-strong`, default `true`).
> Since 2026-11-07 the pass is skipped when the answer is grounded in retrieved chunks or a
> successful tool result (`StrongAgent.chat` returns a `Result` with `sources()` and
> `toolExecutions()`): the verifier sees only the question and the answer, so it can't check
> those, and the check plus rewrite cost ~16 s.

`auto` is the recommended OpenWebUI/default model — it lets the `PromptClassifier` choose the route
rather than always using FastAgent.

**Factual questions → RAG probe.** A plain factual question ("what does IDIC stand for?") can't be
sorted by wording alone — it may be about the knowledge base or general knowledge. The classifier
returns `probe` for short questions (under 30 chars, ending in `?` or starting with a question word,
not an image ask) and for longer questions that match no stronger signal and either contain "what
is / who was / when did / how do I…" or start with what/who/when/where/which/how/define (widened
2026-10-30 — "who designed the Enterprise-D's warp core?" used to fall through to brainiac). Long
"why…" and "explain…" prompts still go to brainiac. `ClusterService.classifyAuto` then asks `RagProbe` (`com.lantz.airouter.rag`): one
top-1 Qdrant search on `documents_v2`, no reranker, about a second. A best chunk at or above
`cluster.routing.rag-probe-min-score` (0.60) routes to `rag`, anything else (or a Qdrant error) to
`fast`; `0` disables the probe. Calibrated 2026-10-29: wiki questions scored 0.63–0.76, general ones
0.43–0.58. Before this, every short prompt and "what is…" question went to FastAgent, which made up
answers about wiki topics (IDIC → "Intelligent Data Integration and Computing").

**Asking what a source says → RAG directly** (since 2026-11-07). "What does Baeldung say about
JPA?", "how does Memory Alpha describe the Borg?" and similar (`what/how do/does/did … say /
write / describe / explain / recommend / cover`) are a `rag` signal, alongside "according to" and
"based on the document". Such questions can sit far from the stored wording ("What does Baeldung
Say about JPA?" probed 0.42), and the fast model then invented facts ("formerly Codewars"). The
knowledge base is searched with just the topic (`PromptClassifier.sourceTopic`, passed as
`searchText`): "How does Memory Alpha describe the Borg Queen?" kept 0 of 20 chunks through the
reranker, "the Borg Queen" kept 6. When nothing survives, `ragRetriever` hands RagAgent the line
"No document in the knowledge base matched this question." (`ClusterConfig.NO_MATCHING_DOCUMENTS`)
so it says so; with no chunks at all the 4B model answered from memory and invented details.

## Streaming

`AnthropicController` and `OpenAiController` detect `"stream": true` and return
`text/event-stream` (SSE) responses.

**FastAgent path:** Proxies Ollama `/api/chat` stream in real time — tokens appear as they
are generated.

**Streaming `auto` is classified too** (since 2026-10-29). All three streaming paths (OpenAI,
Anthropic, Ollama) call `DispatchService.resolveStreamingCategory(model, prompt)`; for `auto`,
`ClusterService` runs the classifier and RAG probe. Only a `fast` result streams live; a specialist
result (`rag`, `brainiac`, `code`, …) runs synchronously and arrives as one chunk. Anthropic
structured-output meta-requests (`output_config`, e.g. title generation) skip classification and
stay on the fast path. Previously streaming `auto` always streamed from the fast model, bypassing
the classifier.

**OpenAI streaming runs MCP tools on the fast route** (since 2026-11-07). The live fast stream
calls Ollama directly and skips tool detection, so `OpenAiService` now checks
`dispatch.findMcpTool(prompt)` when the route is `fast`. On a match it sends the request through
`streamByCategory("fast", …)` instead, whose `routeByCategory` runs the tool and returns the
narrated answer as one piece. Before this, streaming OpenAI `auto` answered "what's the weather in
Boston?" and "who is…" questions from the model's weights. The Ollama-format path already checked
for tools first.

**Ollama-format clients (`/api/chat`, `stream: true`):** specialist aliases run synchronously as
above. `fast`, `auto` classified as fast, or a model served on the fast node stream live from the
fast model (`DispatchService.fastStreamModel`). Any other model the registry knows goes through normal
dispatch. Only an unrecognised model name — a client that can't choose one, e.g. Reins — gets
`ollama.fallback-category` (currently `brainiac`). Before 2026-10-23 the fallback caught
everything that wasn't a specialist alias, including `fast` and `auto`.

**RAG streams progressively** (OpenAI and Ollama formats, since 2026-10-30). Specialist routes
go through `DispatchService.streamByCategory(category, sid, prompt, onText)`. `ClusterService`
streams `rag` from `RagAgent.answerStream` (a `TokenStream` on `fastStreamingModel`, the streaming
twin of `fastModel`), so the answer starts as soon as retrieval and reranking finish (~0.5–1 s)
instead of arriving whole. A prompt answered by an MCP tool or a pending confirmation still
arrives as one piece. The Anthropic path keeps its single-payload specialist handling (and its
duplicate-request dedup); Claude Code doesn't use `rag`/`auto`.

**Brainiac streams too** (local provider, OpenAI and Ollama formats, since 2026-11-07).
`StrongAgent.chatStream` (on `strongStreamingModel`, the streaming twin of `strongModel`) sends
text as gpt-oss writes it; its tool calls (web search, page fetch) run before the text starts.
Verification can only judge a finished answer, so on this path it runs afterwards: an answer
grounded in retrieved chunks or a successful tool call skips it, and otherwise any claims the
verifier flags are appended as a "Verification notes" section rather than rewritten. A cloud
brainiac provider (Groq/Gemini/Anthropic) still arrives as one piece.

**Other specialist paths (planner, coder, critics):** Synchronous inference; the
default `streamByCategory` hands the whole result over as one piece, wrapped as a single
SSE/NDJSON payload with correct stop events — client format is valid even without progressive
streaming.

**MCP tool_use:** When `AnthropicController` detects an MCP tool request (via
`ClusterMcpTools.findMcpTool()`), it emits a proper Anthropic `tool_use` SSE sequence
(`stop_reason: "tool_use"`). Claude Code then calls `POST /mcp tools/call` directly.
The tool result comes back as a `tool_result` follow-up `/v1/messages` request.

**Tool result narration:** `AnthropicService` inspects the `tool_result` follow-up to
determine how to respond. It walks the message history to find the assistant's `tool_use`
block, strips the `mcp__server__` prefix from the tool name, and looks up the matching
`ToolDefinition`. If `ToolDefinition.needsNarration()` is `true`, the result is sent to
the fast model (qwen3.5:4b) with a narration prompt so the LLM presents it conversationally. If `false`,
the result text is returned to Claude Code verbatim without any LLM pass.

Currently `needsNarration = true`: `get_weather_forecast` (structured markdown report,
loaded externally from the bundled `mcpsample` server). `needsNarration = false` for all
internal cluster tools (`generate_image`, `deep_code_review`, `review_file`,
`review_directory`, `generate_with_plan`, `web_search`, `activate_skill`).

That flag governs Claude Code's `tool_result` follow-ups only. On the keyword-dispatch path every
client hits (OpenAI/Ollama/Gemini, and `rag`/`auto` before RAG runs), `ClusterService.executeMcpTool`
narrates every non-image tool result through FastAgent with `ProtocolUtils.narrationPrompt(question, toolText)` (frontend-protocols; the Ollama and Anthropic tool paths there use the same prompt).
It passes the user's question and tells the model to lead with the answer. Before 2026-11-07 the
prompt said "provide a concise, conversational response based on this data" without the question,
and every web-search answer opened with "Based on the search results…". A prompt starting with
"who is"/"who are" (over 20 chars) triggers `web_search` before the RAG probe's route runs.

**Claude Code `<system-reminder>` stripping:** Claude Code injects its own meta-content
(`<system-reminder>` blocks, `<session>` wrappers) into every user message. The Anthropic
protocol layer (`AnthropicService`/`AnthropicUtils.stripSystemReminders()` in
`com.lantz:frontend-protocols`) removes these before the prompt reaches any model to prevent
20 KB+ prompt bloat.

## Tools

### MCP tools (via `com.lantz:mcpserver`)

The MCP server is provided by the **`com.lantz:mcpserver`** library (see `../mcpserver`).
`McpController` handles the JSON-RPC 2.0 protocol; `ClusterMcpTools` implements `McpToolProvider`
with a `List<ToolDefinition>` of internal cluster tools, plus any tools auto-discovered from
external MCP servers (`com.lantz.mcpclient.ExternalMcpRegistry`).
`ClusterMcpTools` advertises `mcpServerName()` → `"private-cluster"` (from `mcp.server.name`) so
the MCP `initialize` handshake presents a meaningful identity to Claude Code and other MCP clients.

Internal tool definitions live in the `ClusterMcpTools` constructor, each created via
`ToolDefinition.of()` (each implemented by a dedicated class in `com.lantz.airouter.tools`):

| Tool | Input | Pipeline |
|------|-------|----------|
| `generate_image` | `prompt` | SCS enhancement → Ollama `/api/generate` → saves PNG → returns URL + inline base64 |
| `deep_code_review` | `code` | Coder suggestions → Critic 1 + 2 in parallel |
| `review_file` | `path` | Reads one file → full Coder + dual-Critic pipeline |
| `review_directory` | `path` | Walks directory, chunks by package, full pipeline per chunk |
| `generate_with_plan` | `description` | Planner → Coder → Critic 1 + 2 in parallel |
| `web_search` | `query` | SearXNG search → top-5 results as Markdown |

When any Agent Skills are bundled, an `activate_skill` tool (input `skill_name`) is also
registered — it returns the named skill's full instructions. `get_weather_forecast` is loaded
externally from the bundled `mcpsample` server, not defined here.

**`web_search` vs weather:** `WebSearchTool.isWebSearchRequest` intentionally does **not**
match weather/forecast prompts. Because `web_search` precedes the external
`get_weather_forecast` in the tool list, matching "weather"/"forecast" there would shadow the
dedicated weather tool, so those prompts fall through to `get_weather_forecast`.

### Image prompt enhancement

Before sending to the image model, `GenerateImageTool.generateImage()` calls qwen3.5:4b
(fastModel, thinking disabled) with a Subject-Context-Style (SCS) system prompt to enrich the bare user description
into a detailed single-paragraph prompt covering subject, context, and style. Adds ~8 s; small
against Flux's generation time (~45 s at 512×512, ~3½ min at the model's default size with
`cluster.image.width/height=0` — measured 2026-10-23 on the 16GB M4; lower the size if images get
slow).

**Flux runs on its own Ollama 0.32.5 instance** (moved 2026-10-26 from the M4 Mini, where the pinned
model pushed the 16GB machine into heavy swap). Ollama 0.32.6+ removed image generation (requests
fail with `image generation models are not currently supported`), so the 128GB M1 Ultra
(`defiant.blantz.net`) runs a second, image-only Ollama on port **11435** from the 0.32.5 app bundle, with
its own models directory, next to its main, current Ollama on 11434. Install steps and stop/start
commands are in `deploy/com.lantz.ollama-image.plist`. When a current Ollama supports image models
again, move Flux to the main instance and retire this one. The M4 no longer needs Ollama 0.32.5.

Controlled by `application.properties`:
```properties
# true  — enrich prompt via qwen3.5:4b before sending to Flux (default)
# false — send the raw user prompt directly (useful for A/B testing or pre-detailed prompts)
cluster.image.enhance-prompt=true
```

Override at runtime without rebuilding:
```bash
./run.sh --cluster.image.enhance-prompt=false
```

The log shows before/after on every generation:
```
INFO  GenerateImageTool.generateImage: enhancing prompt — original='a sunset over the ocean'
INFO  GenerateImageTool.generateImage: enhanced prompt — result='A blazing sun descends toward...'
INFO  GenerateImageTool.generateImage: sending to model='x/flux2-klein:4b' (enhanced)
```

### Image serving

Generated images are saved to the image directory (default `/tmp/ai-router-images/`, configurable
via `image.dir`) on the router machine and served at:
```
GET http://defiant.blantz.net:8080/images/{uuid}.png
```
`GenerateImageTool` returns the HTTP URL in its result string. `ImageController` serves the files
and evicts those older than `image.eviction-days` (default 14) on a once-daily background scan —
kept long (days, not minutes) since an image referenced by a conversation's `edit_image_url` needs
to still be fetchable well after the session that generated it.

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
`timeout` is in milliseconds — image generation takes up to 90 s; `review_directory` on a
large project can take several minutes. Set to 600 000 (10 min).

### How MCP tool invocation works

Claude Code's MCP tool calls require a two-layer protocol:

1. Claude Code includes the tool definitions in every `/v1/messages` request
2. The AI model responds with a `tool_use` content block naming the tool
3. Claude Code calls `POST /mcp tools/call` with the tool name and arguments
4. Claude Code sends the `tool_result` back to `/v1/messages`

This only works when Claude Code is connected to the **real Anthropic API**. When connected
to the router, step 2 fails because the local agents have no tool-calling wired and cannot return
Anthropic-format `tool_use` blocks. The Anthropic protocol layer compensates by detecting tool requests via the
keyword-matching predicates each tool registers (e.g. `GenerateImageTool::isImageRequest`,
`WebSearchTool::isWebSearchRequest`) through `ClusterMcpTools.findMcpTool()`, then emitting
synthetic `tool_use` SSE blocks so Claude Code still calls `/mcp` correctly.

## Agent Skills

Agent Skills (Anthropic's Agent-Skills format) are bundled under
`src/main/resources/skills/<name>/SKILL.md` — YAML front matter (`name`/`description`) plus an
instruction body. Sibling files load as bundled resources (a `scripts/` subdirectory is
excluded); `src/main/resources/skills/README.md` documents the format and is itself ignored
(no `SKILL.md`).

`SkillRegistry` (`com.lantz.airouter.skills`, a `@Component`) loads the skills at startup via
`ClassPathSkillLoader` and wires them into two places:

- `ClusterConfig.getSystemMessage()` appends `catalogForSystemPrompt()` — a catalogue of
  available skills (name + description) injected into the FastAgent / Ollama-stream system prompt.
- `ClusterMcpTools` registers an `activate_skill` tool (only when at least one skill is present)
  that returns a named skill's full instructions on demand.

When no skills are present the feature is fully dormant: empty catalogue text, no
`activate_skill` tool.

`SkillRegistry` also merges in skills contributed by plugins (`src/main/resources/plugins/<name>/SKILL.md`)
— see the **Plugins** section below for the full picture of how skills, plugins, and
`mcp.properties` relate.

The `com.lantz.airouter.skills.override` package (`Skill`, `SkillResource`, `Skills`,
`ClassPathSkillLoader`) is a **permanent, intentional divergence** from `dev.langchain4j.skills.*`
(LangChain4j is pinned at `1.21.0` here), not a stand-in awaiting a swap. The official
`langchain4j-skills` module now exists in the BOM, with matching `dev.langchain4j.skills.
{Skill,Skills,SkillResource,ClassPathSkillLoader}` type names — but investigation (live-tested
against the real fat-jar packaging and the fixture set used by `SkillRegistryTest`) found it is not
behavior-compatible:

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

`ClassPathSkillLoader`'s and `Skill`'s extra leniency (directory-name fallback, no validation
throws) is what this codebase actually relies on, so the override package is not dead weight to
clean up — see `SkillRegistry`'s own javadoc for the full detail. Re-check these three gaps against
whatever LangChain4j version is current before ever attempting this swap again.

**Caveat (activation is incomplete):** the `@AiService` agents have **no tool-calling wired**, so
the `activate_skill` tool only works for tool-capable MCP clients (e.g. Claude Code over `/mcp`),
**not** the local chat path. The router-side match-and-inject activation approach is still pending
— see `documentation/Skills_Activation_Design.md`.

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

- **`plugins.properties`** (`com.lantz.airouter.plugins.PluginProperties`) — defines what plugins
  exist. `plugins.entries[N].name` + an optional `mcp-url` (HTTP) and/or `stdio-jar` (bundled jar,
  classpath-relative, e.g. `plugins/weather-plugin.jar`) + `enabled` (default `true` — gates the
  tool connection only; connecting has real cost, spawning a process or opening an HTTP client).
  A plugin's skill is only ever loaded if a matching `entries[*].name` exists here — directory
  presence under `plugins/` alone is not enough. See `plugins.properties`'s own comments for the
  full schema and `src/main/resources/plugins/README.md` for the on-disk layout convention (the
  stdio jar must be a **sibling** of the skill directory, not nested inside it, or
  `ClassPathSkillLoader` will misread it as a skill resource).
- **`skills.properties`** (`com.lantz.airouter.config.SkillsConfig`) — `disabled-names[*]` and
  `disabled-plugins[*]`, unioned into one exclusion set `SkillRegistry` applies to every skill it
  finds, built-in or plugin-sourced. Skills are opt-out: present (and, for plugin skills, listed in
  `plugins.properties`) means active unless named here. By convention a plugin's skill name equals
  its plugin name (don't override `name:` in a plugin `SKILL.md`'s front matter), so
  `disabled-plugins` and `disabled-names` are the same exclusion set, just organized two ways.
- **`tools.properties`** (`com.lantz.airouter.config.ToolConfig`, renamed from the former
  `ExternalMcpConfig`) — `disabled-names[*]`, checked **universally** by `ClusterMcpTools` against
  the fully assembled tool list (internal router tools, `activate_skill`, external MCP servers,
  and plugins) — a tool can be turned off by name regardless of source. `ToolConfig.filterTools()`
  (narration flags + `TOOL_MODE_MAP` usage-mode overrides) is unrelated and unchanged — it's a
  post-processing hook applied only to external/plugin tools before they're merged in, not an
  on/off switch.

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
  `PluginProperties` whitelist, then removes anything in `SkillsConfig`'s exclusion set. The old
  single-arg constructor (`new SkillRegistry("skills")`) still works — it loads only built-in
  skills, no plugin merging, no filtering — kept for the many existing test call sites.
- `DashboardStatusController` probes plugin MCP clients the same way as external ones, under a
  `plugin_<name>` status key (alongside the existing `mcp_<name>` keys) — note neither currently
  renders in the dashboard UI (`static/index.html`'s service grid is a separate, hardcoded list);
  both are present in the `/api/status` JSON only.

## RAG pipeline

The retrieval pipeline has two stages:

**Stage 1 — Bi-encoder (Qdrant):** `QdrantDirectRetriever` embeds the current user message with
`AllMiniLmL6V2EmbeddingModel` (384-dim cosine) and fetches the top-`maxResults` candidates from
Qdrant that exceed `minScore`. `QdrantDirectRetriever` is an inner class in `ClusterConfig` that
adds `withVectors=true` to every search — a flag LangChain4j's built-in store omits, causing
cosine scoring to fail.

**Stage 2 — Cross-encoder reranker:** `TeiScoringModel` (`com.lantz.airouter.rag`) calls
`POST /rerank` on the `reranker` service (`../reranker`, `bge-reranker-v2-m3`, TEI-compatible API)
on the 128GB M1 Ultra (`defiant.blantz.net:8090`). The cross-encoder sees the full query + each chunk together, producing true
relevance probabilities in [0, 1]. Any chunk scoring below `cluster.reranker.min-score` (0.7 in
`reranker.properties`) is dropped before the agent sees it. When all chunks are dropped, the agent receives no RAG
context and answers from its weights — correct behaviour when the collection has no relevant
content.

This two-stage approach fixes bi-encoder false positives (e.g. "Flash TV series" retrieving Star
Wars chunks from a Star Trek/Star Wars-dominated collection) by adding a second filter that scores
query-chunk pairs jointly.

Tuned via `retriever.*` and `cluster.reranker.*` properties in `application.properties`:

| Agent | Retriever | Qdrant minScore | maxResults | Reranker minScore |
|-------|-----------|-----------------|------------|-------------------|
| PlannerAgent | plannerRetriever | 0.40 | 20 | 0.7 |
| CoderAgent   | coderRetriever   | 0.40 | 20 | 0.7 |
| RagAgent     | ragRetriever     | 0.30 | 20 | 0.7 |
| StrongAgent / FastAgent | generalRetriever | 0.40 | 20 | 0.7 |

`maxResults` is 20 (up from 5–8) to give the reranker enough candidates to find the 1–3 truly
relevant chunks.

**Reranker service** (`bge-reranker-v2-m3`, 568 M params; replaced the TEI Docker container on the
Intel Mini):
- Runs as launchd service `com.lantz.reranker` on the 128GB M1 Ultra (defiant), on its GPU
  (`--device mps`) — see `../reranker/README.md`. Moved 2026-10-30 from the M2 Max, where it ran on
  CPU (the 32GB machine's GPU memory is taken by the critics' model): 20 chunks went from ~2.4 s to
  ~0.3 s (0.4–0.65 s while a model is generating on the same GPU). It costs ~2.5 GB of memory.
- Health: `/usr/bin/curl http://defiant.blantz.net:8090/health`
- Config: `cluster.reranker.*` in `reranker.properties`; `cluster.reranker.enabled=false` bypasses
  reranking without a code change
- Original design doc: `documentation/Reranker_TEI_Design.md`

Qdrant runs on the NAS at `10.0.0.254:6334` (gRPC port — **not** 6333 which is REST).
Requires API key set in `application.properties` (`qdrant.api-key`).
The `documents_v2` collection (created and filled by ingest-watcher) must exist before the router starts (384-dim cosine vectors for AllMiniLmL6V2).

## Chat memory

Each agent holds per-session history in `SessionMemoryStore` (30-minute idle eviction):

| Client       | Session ID source                          |
|--------------|--------------------------------------------|
| OpenWebUI    | `id` field in the OpenAI request body      |
| Claude Code  | SHA-256 hash of API key + hour bucket      |
| React app    | `X-Session-Id` request header              |
| Other OpenAI clients (built-in `/chat` page, Continue.dev) | `openai:` + SHA-256 of client IP + the conversation's first user message |

OpenAI clients that send no session id resend the whole conversation every turn, so the first user
message identifies the conversation (`SessionIdExtractor.fromConversation`, since 2026-11-07).
Before that each turn got a random session and the agents' memory started empty every time. The
live fast stream on the OpenAI path also sends Ollama the earlier turns from the request body, not
only the current prompt; earlier it was stateless, so a follow-up like "summarize that course" had
nothing to refer to.

All agents' memory providers write to the one `SessionMemoryStore` under the bare session id, so
the agents share a single history per session. When an OpenAI request carries earlier turns,
`OpenAiService` hands them to `ClusterService.useClientHistory`, which replaces that history with
the client's copy (last 40 messages) before routing. RAG, brainiac and the other routes then see
the same conversation as the fast stream, including turns the fast stream answered (it writes
nothing to memory itself). The first turn of a conversation with a derived session hands over an
empty history, which clears the session: a new conversation that opens with the same message would
otherwise inherit the old one's memory. The Ollama-format path doesn't do this yet.

**Follow-ups route with the previous question** (`classifier/FollowUp`, since 2026-11-07). A prompt
of up to 120 characters that refers back ("it", "its", "that", "this", "they", "he", "his", "she",
…) is joined to the session's previous user question for the `auto` classifier, the RAG probe,
RAG/strong retrieval and a `web_search` query. So is a prompt that matches no routing signal at all
(`PromptClassifier.isFallback`, e.g. "provide me a more detailed contents of the course"), which
in a conversation is usually a continuation. If the joined text still matches no signal, it is
probed: a knowledge-base match goes to `rag`, anything else stays on the `brainiac` default.
For the probe and the knowledge-base search (not the classifier or web search), the joined text
also carries the first sentence of the previous answer (`FollowUp.withPreviousExchange`, ≤200
chars), which often names the subject the question didn't: the Baeldung continuation scored 0.58
with question + prompt and 0.79 with the answer's opening, while a general follow-up stayed at
0.43. `ClusterService` passes it to `RagAgent`/`StrongAgent` as the `searchText`
`InvocationParameters` entry (`FollowUp.SEARCH_TEXT`), which `QdrantDirectRetriever` searches and
reranks with; without it the retriever joins pronoun follow-ups itself from the query's chat
memory. Tool detection still looks at the prompt alone, and the model answering gets the prompt as
typed plus the history. Before this, "who is famous for completing it?" after a Kessel Run question
web-searched the bare follow-up, "what does its symbol look like?" after IDIC missed the RAG probe,
and "provide me a more detailed contents of the course" took 47 s on a web-searching brainiac
although the course outline is in the knowledge base.

Memory limits (`application.properties`): Planner/Coder/Critics/RAG use `TokenWindowChatMemory`
(default 16 384 tokens, `memory.token-limit.*`); FastAgent and StrongAgent use
`MessageWindowChatMemory` (40 messages = 20 exchanges, `memory.message-limit.fast`). Idle
eviction is `memory.session-timeout-minutes` (30).

## Warmup

`ModelWarmupService` fires on `ApplicationReadyEvent` and sends a `keep_alive: -1` request
to every Ollama node in parallel. This pre-loads all models into GPU memory before the first
user request and keeps them resident indefinitely (overriding Ollama's 5-minute idle eviction).
The ONNX embedding model is also pre-initialized on startup.

Each warmup HTTP call retries up to `warmup.retry.max-attempts` times (default 3), waiting
`warmup.retry.delay-ms` between attempts (default 3000). This exists because a full machine
reboot restarts Ollama and the router together — the very first warmup request can race Ollama's
own startup and get a fast, misleading rejection (e.g. `{"error":"model is required"}` or
`{"error":"model '...' not found"}`) even though the model is present, moments before Ollama
would have answered correctly. A plain router-only restart (Ollama already running) never hits
this, so it's only ever observed right after a reboot.

Set `OLLAMA_KEEP_ALIVE=-1` on the fast node (the M1 Ultra 128GB) to prevent LangChain4j's real inference calls from
resetting the keep-alive timer back to 5 minutes:
```bash
launchctl setenv OLLAMA_KEEP_ALIVE -1  # macOS, then restart Ollama
```

## Temp-directory housekeeping

Two kinds of per-start files used to pile up in `java.io.tmpdir` (`$TMPDIR`, under `/var/folders`
on macOS) — one set per restart, never removed when the router was killed:

- **`mcp-*.jar`** (~24 MB each): bundled stdio MCP servers (`src/main/resources/mcp/*.jar`, e.g.
  mcpsample) are copied out of the fat jar and run as `java -jar <tmp>` subprocesses by
  `ExternalMcpRegistry` / `PluginRegistry`. `McpClientSupport.extractJar` (mcpclient) now deletes
  stale `mcp-*.jar` once per JVM, before its first extraction (`StaleJars`).
- **`tomcat.8080.*` / `tomcat-docbase.8080.*`**: embedded Tomcat's base dir and empty document
  root. `TomcatDirectoriesConfig` now points both at fixed dirs under `router.tomcat.dir` (default
  `~/.ai-router/tomcat/{base,docbase}`) and removes this port's random-named leftovers at startup.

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
│   ├── agents/                        @AiService interfaces (EXPLICIT wiring)
│   │   ├── PlannerAgent.java       plannerModel (qwen3.6:35b-mlx), plannerRetriever
│   │   ├── CoderAgent.java         coderModel (qwen3.8:27b-mlx), coderRetriever
│   │   ├── Critic1Agent.java       critic1Model (qwen3.6:35b-mlx) — correctness/bugs
│   │   ├── Critic2Agent.java       critic2Model (qwen3.6:35b-mlx) — design/security
│   │   ├── RagAgent.java           fastModel (qwen3.5:4b), ragRetriever
│   │   ├── FastAgent.java          fastModel (qwen3.5:4b), general chat
│   │   └── StrongAgent.java        high-capability route (wired to strongModel, gpt-oss:120b)
│   ├── classifier/
│   │   └── PromptClassifier.java     heuristic complexity/category classifier (auto routing)
│   ├── config/
│   │   ├── ClusterConfig.java        OllamaChatModel beans, QdrantClient, retriever beans;
│   │   │                             inner QdrantDirectRetriever (Qdrant stage 1 + reranker stage 2);
│   │   │                             implements LocalConfig
│   │   ├── RequestLoggingFilter.java inbound request logging filter
│   │   ├── SkillsConfig.java         @ConfigurationProperties("skills") — disabled-names/-plugins
│   │   └── ToolConfig.java           @ConfigurationProperties("tools") — narration/usage-mode
│   │                                 overrides (filterTools) + universal disabled-names
│   ├── plugins/                      Plugins (see "Plugins")
│   │   ├── PluginProperties.java     @ConfigurationProperties("plugins") — plugins.entries[*]
│   │   └── PluginRegistry.java       @Component — connects each enabled entry's tool server(s)
│   ├── rag/
│   │   ├── RagProbe.java             top-1 Qdrant check: does an auto factual question go to RAG?
│   │   └── TeiScoringModel.java      cross-encoder reranker; calls /rerank on defiant
│   ├── controller/
│   │   ├── AdminController.java            POST /api/admin/refresh (registry refresh)
│   │   ├── DashboardStatusController.java  GET /api/status health proxy
│   │   └── ImageController.java            GET /images/{filename}; image.dir + eviction
│   ├── memory/
│   │   ├── ChatMemoryConfig.java     ChatMemoryProvider beans per agent
│   │   └── SessionMemoryStore.java   ConcurrentHashMap with idle eviction
│   ├── provider/
│   │   └── ProxyService.java         forwards requests to non-Ollama (cloud) backends
│   ├── registry/                     dynamic backend topology (backends[*] props)
│   │   ├── BackendProperties.java    @ConfigurationProperties binding POJO (Lombok)
│   │   ├── BackendConfig.java        immutable backend snapshot
│   │   ├── BackendType.java          OLLAMA | OPENAI | ANTHROPIC | GEMINI
│   │   ├── BackendsConfiguration.java binds the backends[*] list
│   │   └── BackendRegistry.java      live model index + health + periodic refresh
│   ├── service/
│   │   └── ClusterService.java       implements DispatchService; routes to agents/backends
│   ├── skills/                       Agent Skills (see "Agent Skills" and "Plugins")
│   │   ├── SkillRegistry.java        @Component — loads skills, catalogue + activate_skill
│   │   └── override/                 lightweight stand-in for dev.langchain4j.skills.*
│   │       ├── Skill.java / SkillResource.java / Skills.java
│   │       └── ClassPathSkillLoader.java
│   ├── tools/                        MCP tool implementations (one class per tool)
│   │   ├── GenerateImageTool.java / DeepCodeReviewTool.java
│   │   ├── ReviewFileTool.java / ReviewDirectoryTool.java
│   │   ├── GenerateWithPlanTool.java / WebSearchTool.java
│   ├── utils/
│   │   ├── ClusterMcpTools.java      implements McpToolProvider; internal + external tools
│   │   └── ToolUtils.java            streaming/collection helpers
│   └── warmup/
│       └── ModelWarmupService.java   pre-loads all models at startup, sets keep_alive=-1
│
└── (com/lantz/protocol/  →  in the com.lantz:frontend-protocols library)

The generic wire-format protocol layer (Anthropic/OpenAI/Ollama/Gemini controllers + services,
FormatAdapter, ProtocolUtils, SessionIdExtractor, DispatchService/LocalConfig interfaces) lives in
**`com.lantz:frontend-protocols:1.0.0`** (`../frontend-protocols`, package `com.lantz.protocol`).
It is pulled in as a dependency and component-scanned via
`scanBasePackages = {"com.lantz.airouter", "com.lantz.protocol"}`. The external MCP client
(`ExternalMcpRegistry`, `McpClientSupport`) now lives in the `com.lantz.mcpclient` package (pulled
in via the MCP libraries), not in this project. `ClusterService` implements the `DispatchService`
seam; `ClusterConfig` implements `LocalConfig`.

src/main/resources/
├── application.properties            cluster config + backends[*] topology
├── mcp.properties                    MCP server identity/transport + external HTTP MCP servers
├── plugins.properties                plugins.entries[*] — see "Plugins"
├── skills.properties                 skills.disabled-names[*] / disabled-plugins[*]
├── tools.properties                  tools.disabled-names[*] — universal tool on/off
├── mcp/
│   └── mcpsample-1.0.0.jar          bundled weather MCP subprocess (get_weather_forecast)
├── plugins/
│   ├── README.md                     plugin layout convention (flat-jar-sibling rule)
│   └── <name>/SKILL.md               drop-in plugin skills (none bundled by default)
├── skills/
│   ├── README.md                     Agent-Skills format docs (ignored by the loader)
│   └── <name>/SKILL.md               drop-in Agent Skills (none bundled by default)
└── static/index.html                 Cluster dashboard
```

## Protocol package design

The `com.lantz.protocol` package was extracted into the **`com.lantz:frontend-protocols`**
library (`../frontend-protocols`). It contains generic wire-format protocol code with no
dependency on the private cluster — the deployment-specific seams are the `DispatchService`
(routing + MCP tools, implemented by `ClusterService`) and `LocalConfig` (model catalogue +
prompt messages, implemented by `ClusterConfig`) interfaces. To change the protocol layer, edit
that library and `./gradlew publishToMavenLocal`, then rebuild this project.

## Wiring mode

All `@AiService` interfaces use `wiringMode = AiServiceWiringMode.EXPLICIT` because there are
five `OllamaChatModel` beans. Without EXPLICIT, LangChain4j throws an ambiguity error at startup.

| Interface    | chatModel     | chatMemoryProvider    | contentRetriever  | Notes |
|--------------|---------------|-----------------------|-------------------|-------|
| PlannerAgent | plannerModel  | plannerMemoryProvider | plannerRetriever  | minScore=0.40, maxResults=20, reranker |
| CoderAgent   | coderModel    | coderMemoryProvider   | coderRetriever    | minScore=0.40, maxResults=20, reranker |
| Critic1Agent | critic1Model  | critic1MemoryProvider | —                 | qwen3.6:35b-mlx, thinking off — correctness/bugs |
| Critic2Agent | critic2Model  | critic2MemoryProvider | —                 | qwen3.6:35b-mlx, thinking off — design/security |
| RagAgent     | fastModel + fastStreamingModel | ragMemoryProvider | ragRetriever | minScore=0.30, maxResults=20, reranker; `answerStream` streams |
| FastAgent    | fastModel     | fastMemoryProvider    | —                 | qwen3.5:4b; no retriever — RAG goes through RagAgent |
| StrongAgent  | strongModel   | strongMemoryProvider  | generalRetriever  | minScore=0.25, maxResults=20, reranker; wired programmatically in ClusterConfig |

No `@Tool` annotations or `tools = {…}` wiring on the agents — tool invocations go through the MCP
path. (This is why the `activate_skill` tool does not work on the local chat path — see "Agent
Skills".)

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

- **LangChain4j BOM `1.21.0`** — imported in `build.gradle` (`dev.langchain4j:langchain4j-bom`).
  MCP-related artifacts pulled in transitively (`langchain4j-mcp` via `com.lantz:mcpclient`,
  `langchain4j-spring-boot-starter`) resolve to a separate beta line (`1.21.0-beta31`) that the
  BOM manages internally — see `mcpclient`'s own CLAUDE.md if this needs bumping independently of
  the main BOM version.
- **Exactly one `HttpClientBuilderFactory` on the classpath, and no `-D` pin.**
  `langchain4j-http-client-jdk` (via `langchain4j-mcp`) is the only implementation. The plain
  `langchain4j-ollama` module is used rather than `langchain4j-ollama-spring-boot-starter`: the
  starter's autoconfig hard-references `langchain4j-http-client-spring-restclient`, which adds a
  second implementation (a `ServiceHelper` "Found 2 implementations" startup warning, plus an
  `IllegalStateException` at build time unless pinned with
  `-Dlangchain4j.http.clientBuilderFactory`). Nothing here used the starter's autoconfigured bean —
  every `OllamaChatModel`, including `fastModel`, is built in `ClusterConfig`. The
  `langchain4j.ollama.chat-model.*` keys in `application.properties` are plain config read by
  `GenerateImageTool`, not starter configuration. Don't re-add the starter (or anything else that
  pulls in `langchain4j-http-client-spring-restclient`) without removing the other implementation.
- **`truncate(false)` on every `OllamaChatModel`/`OllamaStreamingChatModel` bean** (added with the
  1.19.0 bump; `OllamaBaseChatModel` gained the `truncate` builder option in that release). Ollama's
  server-side default (`truncate=true`) silently drops the front of an over-long prompt and answers
  from what's left, with a normal `200` and no signal anywhere that content was lost. Setting
  `truncate(false)` makes Ollama return an error instead when a prompt exceeds `numCtx`, so an
  over-budget request now fails loudly rather than the coder/critic/RAG pipeline silently reviewing
  a truncated file or dropped context. No caller-side error handling was added for this beyond what
  already existed for backend/HTTP failures.
- **Explicit tool error handlers on `StrongAgent`** (`ClusterConfig.strongAgent`, the only agent
  with tools). LangChain4j 1.21 logs a `ToolErrorHandlingNotice` warning when they're left at the
  defaults, which are due to change. Bad tool arguments go back to the model so it can retry
  (`sendExceptionMessageToLlm`). A failing tool sends the model a generic "tool failed" message
  (`sendGenericMessageToLlmUnlessVisibleToLlm`) rather than the raw exception text, which can carry
  URLs, paths or downstream responses, so the answer still completes without that tool. To show
  the model a specific message, a tool throws `ToolErrorVisibleToLlm`.
- **Cloud "brainiac" providers** (`GroqService`, `GeminiCloudService`, `AnthropicCloudService`;
  `groq.*`, `gemini.*`, `anthropic-cloud.*` in `application.properties`). Each is disabled while
  its API key is blank, and `cluster.brainiac.provider=local` keeps "brainiac" on StrongAgent.
  Models (2026-10-23): `llama-3.3-70b-versatile`, `gemini-3.8-flash`, `claude-sonnet-5-5`. Both
  current Gemini and Claude models reason before answering, so `max-tokens` (16000) covers
  reasoning plus the reply and an empty answer is an error, not a blank string.
  `AnthropicCloudService` reads only `text` blocks (a response can start with `thinking` blocks),
  raises `stop_reason: "refusal"` as an error, sends `output_config.effort`
  (`anthropic-cloud.effort`, default `high`), and opts into server-side refusal fallback
  (`fallbacks: "default"`, beta `server-side-fallback-2026-07-01`; on Sonnet 5.5 it retries only
  `cyber` and `frontier_llm` declines). It still sends `anthropic-version: 2023-06-01`; moving to
  `2026-10-21` is a header change, since it sends no sampling parameters or documents.
- **`com.lantz:mcpserver:1.6.0`** — the MCP server library (see `../mcpserver`). Published to
  `~/.m2`. Rebuild and republish with `cd ../mcpserver && ./gradlew publishToMavenLocal` if
  `McpController`, `McpToolProvider`, or `ToolDefinition` change. The external MCP *client*
  (`com.lantz.mcpclient.*`) and `langchain4j-mcp` are pulled in alongside it.
- **`com.lantz:frontend-protocols:1.0.0`** — the wire-format protocol layer (see
  `../frontend-protocols`), extracted from this project. Republish it before rebuilding here if
  the protocol controllers/services or the `DispatchService`/`LocalConfig` seams change.
- **Lombok `1.18.34`** (`compileOnly` + `annotationProcessor`, plus the test-scope equivalents)
  generates the simple accessors on `BackendProperties` (`@Getter`/`@Setter`). The root
  `lombok.config` sets `lombok.addLombokGeneratedAnnotation = true`, so every generated member
  carries `@lombok.Generated` and JaCoCo excludes it from coverage.
- **`langchain4j-embeddings-all-minilm-l6-v2`** — bundles an ONNX model (~80 MB). Expected.
- **`OllamaImageModel`** does not exist in this LangChain4j version. Image generation calls Ollama's
  `/api/generate` directly via `java.net.http.HttpClient` with `HTTP_1_1` forced (Ollama's
  HTTP/2 implementation silently drops large image responses).
- **Qdrant gRPC port is 6334**, not 6333 (REST). Connecting to 6333 returns HTTP/1.1 text
  and gRPC throws "First received frame was not SETTINGS" (hex `485454502f` = `HTTP/`).

## Build quality gates

`./gradlew check` (and therefore `build`) runs three gates:

- **Spotless** (`com.diffplug.spotless`, google-java-format) — `compileJava` depends on
  `spotlessApply`, so sources are auto-formatted on every build.
- **PMD** (`7.3.0`, `pmd-ruleset.xml`) — runs on main sources (`pmdMain`, after `test`);
  `pmdTest` is disabled.
- **JaCoCo coverage verification** (`jacocoTestCoverageVerification`, wired into `check`) —
  enforces **LINE ≥ 0.95 AND BRANCH ≥ 0.95**. The class scope excludes
  `**/AiRouterApplication.class` and `**/agents/**`. The suite currently clears the gate
  (~0.98 line / 0.96 branch over 763 tests).

`./gradlew bootJar` builds the deployable artifact without running these gates. The OWASP
`dependencyCheckAnalyze` task is configured (fails on CVSS ≥ 7) but opt-in — not wired into
`check`/`build`. `withJavadocJar()` + the `expandJavadoc` task render Javadoc into `javadoc/`.
