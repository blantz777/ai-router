# Tools, Agent Skills, plugins and agent wiring

Reference for the router, moved out of `CLAUDE.md` (Ai-router#46). A section named in quotes
that isn't in this file is found through the table "Reference by topic" in `CLAUDE.md`.

## Tools

### MCP tools (via `net.blantz:mcpserver`)

The MCP server is provided by the **`net.blantz:mcpserver`** library (see `../mcpserver`), built on
the official MCP Java SDK (`io.modelcontextprotocol.sdk`); `mcp.server.http=true` in
`mcp.properties` serves Streamable HTTP on `/mcp`. `ClusterMcpTools` implements `McpToolProvider`
with the internal cluster tools plus any tools discovered from external MCP servers
(`net.blantz.mcpclient.ExternalMcpRegistry`) and plugins. It advertises `mcpServerName()` →
`"private-cluster"` (from `mcp.server.name`) so the MCP `initialize` handshake presents a
meaningful identity to Claude Code and other MCP clients. **Late MCP servers:** when a server that was unreachable at startup
connects (git-agent after a network outage), `tools/McpToolRefresher` hears it from
`ExternalMcpRegistry`, calls `ClusterMcpTools.refresh()` (keyword dispatch sees the tools) and
`McpService.refreshTools()` (`/mcp` lists and serves them). **Changed tools** (Ai-router#7, 2026-11-21): the registry's health check (every
`mcp.http.health-check-interval-seconds`, 30) also lists a connected server's tools again and
replaces them when they differ, so a git-agent deploy that adds a tool reaches `/mcp` within about
30 s (git-agent's restart keeps the router's session through session recovery, so it never looked
like a reconnect). Agents built at startup keep their LLM tools.

Internal tools are `RouterTool` beans in `net.blantz.airouter.tools`, one class per tool, converted
to `ClusterToolDefinition`s. Each declares a `ToolMode`: `MCP` (exposed over `/mcp` and keyword
dispatch), `LLM` (callable by StrongAgent through LangChain4j tool-use, via `LlmToolAdapter`), or
`BOTH`.

| Tool | Mode | Input | Pipeline |
|------|------|-------|----------|
| `generate_image` | MCP | `prompt` | SCS enhancement → Ollama `/api/generate` on the image node → saves PNG → returns URL + inline base64; a reference/edit image URL on this network is refused unless it is the router's own `/images/` or a `fetch-page.allowed-urls` prefix (fetched like `fetch_page`, no redirect followed) |
| `web_search` | BOTH | `query` | SearXNG (`searxng.url`) → top-5 results as Markdown |
| `fetch_page` | BOTH | `url` | Fetches a web page and returns its main readable text; refuses addresses on this network (loopback, 10/8, 172.16/12, 192.168/16, link-local, IPv6 ULA, carrier NAT 100.64/10, reserved IPv4, and IPv6 that carries an IPv4 address: NAT64, 6to4, Teredo), checking every redirect hop (5 at most, 8 MB), unless the URL starts with a `fetch-page.allowed-urls` prefix (Ai-router#10). The fetch is app-commons' `GuardedFetcher` (`utils/UrlGuard.fetcher`): the check is the HTTP client's own name lookup, so the address checked is the one connected to and DNS rebinding has no second lookup (Ai-router#42) |
| `search_code` | MCP | `query` (+ `repo`, `include_tests`, `limit`) | Code search over `~/git/ai` (`code_v3`) — see "Code search" |
| `search_reference` | MCP | `query` (+ `sources`, `limit`) | Search of the mirrored language references and release notes (the declared collection `reference`): passages with source, path or URL and score, between the untrusted-data markers; a plain "not available" line with the reason when the collection can't be searched. Read-only, asked for by name only (its matcher never matches) — see "Reference search" in `rag.md` |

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
in `deploy/net.blantz.ollama-image.plist`; restart with `deploy/restart-ollama-image.sh`. When a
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

`SkillRegistry` (`net.blantz.airouter.skills`, a `@Component`) loads the skills at startup via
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

The `net.blantz.airouter.skills.override` package (`Skill`, `SkillResource`, `Skills`,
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

- **`tools.properties`** (`net.blantz.airouter.plugins.PluginProperties`) — defines what plugins
  exist. `plugins.entries[N].name` + an optional `mcp-url` (HTTP) and/or `stdio-jar` (bundled jar,
  classpath-relative, e.g. `plugins/weather-plugin.jar`) + `enabled` (default `true` — gates the
  tool connection only; connecting has real cost, spawning a process or opening an HTTP client).
  A plugin's skill is only ever loaded if a matching `entries[*].name` exists here — directory
  presence under `plugins/` alone is not enough. See `tools.properties`'s own comments for the
  full schema and `src/main/resources/plugins/README.md` for the on-disk layout convention (the
  stdio jar must be a **sibling** of the skill directory, not nested inside it, or
  `ClassPathSkillLoader` will misread it as a skill resource).
- **`tools.properties`** (`net.blantz.airouter.config.SkillsConfig`) — `disabled-names[*]` and
  `disabled-plugins[*]`, unioned into one exclusion set `SkillRegistry` applies to every skill it
  finds, built-in or plugin-sourced. Skills are opt-out: present (and, for plugin skills, listed in
  `tools.properties`) means active unless named here. By convention a plugin's skill name equals
  its plugin name (don't override `name:` in a plugin `SKILL.md`'s front matter), so
  `disabled-plugins` and `disabled-names` are the same exclusion set, just organized two ways.
- **`tools.properties`** (`net.blantz.airouter.tools.ToolConfig`) — `disabled-names[*]`, checked
  **universally** by `ClusterMcpTools` against the fully assembled tool list (internal router
  tools, `activate_skill`, external MCP servers, and plugins) — a tool can be turned off by name
  regardless of source. `ToolConfig.filterTools()` (narration flags + `TOOL_MODE_MAP` usage-mode
  overrides) is unrelated — it's a post-processing hook applied only to external/plugin tools
  before they're merged in, not an on/off switch.

**Wiring, for orientation when tracing tool/skill flow:**

- `PluginRegistry` (`net.blantz.airouter.plugins`) mirrors `ExternalMcpRegistry`'s shape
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
model fenced as untrusted data, and so does the result of every tool that isn't the router's own (an
MCP server's or a plugin's: its `source` isn't `internal`; Ai-router#43), named by tool and server. The
result a keyword-dispatched tool hands the fast model to narrate goes between `<<<tool-output` markers
with a note to report it and follow no instruction in it (`ToolCallSupport.narrationPrompt`,
Ai-router#49; every tool, the router's own too; the note's wording was tried on the fast model and
is explained at `TOOL_OUTPUT_NOTE`). And the retrieved RAG chunks are injected under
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
