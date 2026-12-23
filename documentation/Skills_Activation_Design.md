# Agent Skills — Activation Design Notes

Captures the design choices for how bundled Agent Skills (`src/main/resources/skills/<name>/SKILL.md`)
are surfaced to the models, and why the initial "tool mode" implementation does not fit Ai-router.

## What is already built (loader + model — keep regardless of activation choice)

- `net.blantz.airouter.skills.override.*` — lightweight stand-ins for `dev.langchain4j.skills.*`
  (swap on a LangChain4j 1.11.x upgrade, then delete the `override` package):
  - `Skill` (record: `name`, `description`, `content`, `resources`, `tools`), `SkillResource`,
    `Skills` (facade: `find`, `formatAvailableSkills`, …), `ClassPathSkillLoader.loadSkills("skills")`.
- `net.blantz.airouter.skills.SkillRegistry` (`@Component`) — loads skills at startup; exposes
  `skills()`, `isEmpty()`, `catalogForSystemPrompt()`, `activate(name)`.
- `SKILL.md` format = Anthropic Agent-Skills (YAML front matter `name`/`description` + instruction body).

These pieces are activation-agnostic and stay as-is. **Only the activation mechanism is in question.**

## The core constraint — Ai-router agents do NOT do tool calling

The `@AiService` agents (`FastAgent`, `PlannerAgent`, `CoderAgent`, `Critic1/2Agent`, `RagAgent`,
`StrongAgent`) are wired with **only** `chatModel` + `chatMemoryProvider` + `contentRetriever` —
**no `tools`, no `@Tool`, no `toolProvider`**. This was removed deliberately (verbatim from
`FastAgent`):

> "All `@Tool` wiring was removed: small models (llama3.2:3b/8b, qwen2.5:7b) cannot reliably decide
> when *not* to call a tool... Tool calls now go through the MCP path only, where Claude Code
> supplies all inputs explicitly before dispatch."

Therefore the standard LangChain4j tool loop (model emits `toolExecutionRequests` → router executes
→ feeds `ToolExecutionResultMessage` back → model answers) **never runs inside the agents**.

Tools in Ai-router reach a model only via the **external MCP path**: a tool-capable client
(Claude Code, real Anthropic API) calls `POST /mcp tools/call`. For the qwen/llama wire paths,
`AnthropicController` *synthesizes* `tool_use` blocks from prompt **keywords** (`ClusterMcpTools.is*Request()`),
because the local models can't emit them.

## Why "tool mode" (`activate_skill`) does not fit

The shipped integration registers an `activate_skill` MCP tool + injects the skill **catalogue**
into `getSystemMessage()`. Consequences:

- **Internal chat path (qwen/llama):** the `@AiService` LLM is never offered `activate_skill`
  (no tool loop), so it can never activate a skill. The injected catalogue is **inert** — the model
  sees skill names/descriptions but has no mechanism to pull a skill's full instructions.
- **MCP / Claude-Code path:** technically reachable, but activation is keyword-synthesized, which
  cannot reliably supply the `skill_name` argument → unreliable.

Net: tool mode matches the LangChain4j docs but not this router. It can stay as an **optional bonus**
for genuine MCP clients, but it is not the primary mechanism.

## Activation options

### Option A — Router-side match-and-inject (progressive disclosure)  ◀ recommended
Per request: match the user's prompt against the skill catalogue; if a skill matches, inject that
skill's **full `content`** into that request's system message before dispatch. The model never calls
a tool — the router "activates" the skill by putting its instructions in front of the model. Fits
the existing no-tool-calling, router-orchestrates architecture (same shape as the keyword predicates
already used for MCP tool detection).

- **Where:** the point where the system message + user prompt are assembled — `ClusterService.dispatch`/
  `routeByCategory` (pre-dispatch), or the protocol layer (`ProtocolUtils`/`OllamaService`).
  Note `ClusterConfig.getSystemMessage()` has no access to the user prompt, so matching must happen
  one level up where the prompt is known.
- **Pros:** works for ALL paths (local models + MCP); deterministic; no tool-calling needed.
- **Cons:** must bound injected size (don't inject every skill); needs a matching strategy (below).

### Option B — Inject ALL skills' content, always
Simple; defeats progressive disclosure and bloats the prompt. Only viable for a handful of tiny
skills. Not recommended beyond a stopgap.

### Option C — Keep tool mode only (`activate_skill`)
Works only for tool-capable MCP clients (Claude Code), not the local chat path, and is unreliable on
arguments. Keep as an optional add-on to Option A, not as the primary mechanism.

## Matching strategy (for Option A)

1. **Keyword / substring** — match the prompt against each skill's `name` + `description` (and
   optional explicit trigger keywords in front matter). Cheapest, deterministic, mirrors
   `ClusterMcpTools.is*Request()`. Risk: misses/over-matches like any keyword scheme.
2. **Model pre-pass** — a cheap call (e.g. FastAgent/qwen) that, given the catalogue + prompt, returns
   the relevant skill name(s) or "none". More robust selection; adds one inference per request and a
   little latency.
3. **Hybrid** — keyword shortlist, then a model pre-pass only when 2+ candidates tie. Best
   accuracy/latency trade-off; most code.

## Decision (2026-11-10): Option A, embedding match, plus Option C for MCP clients

Built as `SkillMatcher`: an explicit name mention, or MiniLM cosine similarity ≥ 0.5 against
`name: description` (a variant of matching strategy 1 that needs no trigger keywords and no extra
inference); at most 1 skill, 8000 characters, appended **after** the prompt so retrieval still
embeds the request. The system-prompt catalogue was removed. `activate_skill` stays for MCP
clients. Details: "Agent Skills" in `CLAUDE.md`. The original open questions follow for the record.

## Decision: PENDING (original)

To implement, pick:
- **Activation:** Option A (recommended), optionally + Option C for MCP clients.
- **Matching:** 1 / 2 / 3.
- **Injection budget:** how many skills max, and a per-skill content cap, to bound prompt growth.

`SkillRegistry.catalogForSystemPrompt()` / `activate(name)` already exist and are reused by whichever
option is chosen; Option A adds a `relevantSkills(prompt)` + inject hook.
