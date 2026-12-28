# Routing: which agent or model answers

Reference for the router, moved out of `CLAUDE.md` (Ai-router#46). A section named in quotes
that isn't in this file is found through the table "Reference by topic" in `CLAUDE.md`.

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

Those patterns are relied on only for a plain request: its last line is one sentence of at most 12
words (`ToolCallSupport.plain`). For anything longer they cut the wrong piece (2026-12-24: "…for a
picnic, then check the forecast for Boston…" became the location), so the arguments of a tool that
isn't the router's own and runs without the user's "yes" are then read by the fast model
(`ToolArgumentReader`, Ai-router#50): it is shown the tool's parameters and the text and answers
with one JSON object, of which only the tool's own parameter names and values of at most 300
characters are kept. The model is also asked when the patterns can't fill a required parameter.
A value that names nothing ("today", "here", "it", …) counts as no value. With no usable answer
for a long request the tool isn't run on the patterns' guess: the request goes on to normal
routing (for a missing required parameter, the question for it, as before). A tool
held for confirmation keeps the patterns' arguments, which the user sees before saying yes. The
router's own tools (`generate_image`, `web_search`, `fetch_page`, …) read the request themselves.
When a tool run this way reports a failure (`ToolErrors`), nothing is narrated: the request goes on
to normal routing, where the model can make the call itself; a call the user confirmed still shows
its failure.

**The user's place (Ai-router#51).** A request can need a place and name none: "should I wear a
coat today?", "weather around me". For a tool with a parameter named `location`, `city`, `place`,
`address` or `where` (one a model reads arguments for, run without a "yes"), `UserPlace` stands in:

- The patterns' place is relied on only when the plain request's last line ends "in …" or
  "for …", or is a "what about …" follow-up (`ToolCallSupport.namesPlace`). Any other request is
  read by the model, which may leave the place out (an answer it can't put as JSON counts as
  "names nothing", not as a failure; a failed call still stops the tool).
- A place that is missing, or that points at the user or at nothing ("near me", "here", "my area",
  "home", "today"; `UserPlace.meansTheUser`), becomes the user's place: the one given earlier in
  the conversation, else `router.user-place`. The answer then ends "(Place used: ….)", so a wrong
  one is seen at once.
- With neither, the router asks "Where are you?" and holds the call for ten minutes. The reply's
  place ("Boston", "I'm in St. Louis, Missouri.") runs the call, answers the first question and is
  kept for the session (in memory only, 2,000 sessions). A bare "no" drops the call. A reply that
  is a question, runs over eight words, or that the tool fails for, is handled as a message of its
  own. Such a reply counts as a confirmation reply for routing (`isConfirmationReply`).
- `web_search` is not asked about: when a place is known, "near me", "around here", "nearby" and
  "in my area" in its query become "near <place>"; otherwise the query is left alone.

`router.user-place` is blank in the repository, which is public: set it in
`~/.config/ai-secrets/router.user-place`. Nothing is guessed from the client's address. Only the
keyword tool step does this; a request the classifier never sends to a tool is unchanged.

**Step 1 — Short role aliases.** A static map (`RouteResolver.SHORT_ALIASES`) —
`planner`/`coder`/`critic`/`review`/`rag`/`documents`/`brainiac`/`fast`/`vision`/`apple`/
`apple-advanced`/`groq`/`gemini`/`openrouter`/`anthropic`/`fusion`/`auto` — maps a model hint directly to a routing category (`groq`/`gemini`/`openrouter`/`anthropic`
select that cloud provider directly; `fusion` is the panel described under "Fusion" below). `auto` invokes the `PromptClassifier` to pick the route.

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
> pass (`AnswerVerifier`: the first cloud provider of `cluster.cloud.verify-chain` that answers,
> otherwise Critic 1 on a one-shot memory id; see "Cloud chains") runs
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
keyword match (and skips the context match); otherwise the keyword match stands, with one
exception (Ai-router#52): a tool route at score ≥ 0.30 whose runner-up is `fast` (small talk in the
same prompt holds it under the bar) picks its tool over a different keyword tool when it leads that
tool's own route by the tool margin, since a tool runs either way ("tell me a joke, then whether I
should wear a coat today" goes to the weather tool, not to a web search for its "today"; a factual
runner-up such as `probe` keeps the keyword). `routes.tsv` ends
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
(`net.blantz.airouter.rag`): one top-1 Qdrant search on `documents`, no reranker, about a second.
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

### Routing classes (`net.blantz.airouter.service`)

| Class | Responsibility |
|---|---|
| `ClusterService` | `ChatBackend` implementation: the one `chat()` flow for every protocol (history, client tools, memory commands, structured output, the streaming choices) |
| `ChatRouting` | the routing facade split out of `ClusterService` (Ai-router#25): `dispatch` by model hint, `routeByCategory` / `streamByCategory`, the model lookups (`fastStreamModel`, `isKnownModel`, specialist and streaming category, `findMcpTool`) |
| `FastStreamService` | the live fast stream: direct streaming `/api/chat` to the fast node (system message, trimmed history, `think:false`, `num_ctx`, `num_predict`); a gone client closes the body so Ollama stops |
| `SpecialistCoalescer` | duplicate parallel Claude Code specialist requests answered once (session + category, 3 s window): `stream` — the first request streams, a duplicate gets the whole answer as one piece |
| `ToolCallSupport` | tool arguments from free text (locations, paths, code, image URLs, the image-edit marker), image-edit follow-ups, narration prompts |
| `RouteResolver` / `RouteDecision` | `SHORT_ALIASES`; one decision per request (routing + search text, tool match, pending-confirmation flag; `auto` classification + RAG probe via `classified()`) |
| `KeywordToolDispatcher` | tool detection (direct + context), arguments, confirmation gate (`PendingToolCallStore`), execution + narration |
| `ToolArgumentReader` | a tool's arguments read from a longer request by the fast model (Ai-router#50) |
| `UserPlace` | where the user is, for a request that needs a place and names none: per session, else `router.user-place`, else asked once (Ai-router#51) |
| `CategoryRouter` + `RouteHandler`s | category → handler (`Plan`/`Code`/`Review`/`Rag`/`Fast`/`Strong`/`Vision`/`Apple`/`Cloud`×3), tool step, timing logs, the default fast/auto-upgrade route |
| `PassthroughRoute` | routes that take a whole OpenAI body (`VisionRouteHandler`, `AppleRouteHandler`); `ClusterService.passthrough` asks each |
| `RegistryDispatcher` | registry models: agent vs proxy, failover, unhealthy marking, image-only note |
| `StrongAnswerService` / `AnswerVerifier` | brainiac provider switch, local StrongAgent (+ streaming), grounding; verify/correct pass |
| `FusionRouteHandler` / `FusionPanel` / `FusionProperties` | the `fusion` alias (Ai-router#56): a panel of models asked at once, one answer written from theirs by `agents.FusionJudge` |
| `ConversationMemoryService` | client history, recorded tool exchanges, `FollowUp` routing/search text, one-shot verifier memory |

A streaming `chat()` calls `resolveStreamingCategory` and then `streamByCategory` /
`routeByCategory` for one request. A classified `auto` decision made with a session id is
remembered under (session, prompt) for 30 s and taken by that second call, so neither the
classifier nor memory is read twice; a session's entries are dropped when `useClientHistory`
changes its memory. Every protocol resolves with its session.

## Fusion (Ai-router#56)

`model=fusion` asks several different models the same question at once and has a judge write one
answer from theirs. Only a request that names the alias gets it: it has no examples in
`routing/routes.tsv`, so the classifier never chooses it. It is **off by default**
(`cluster.fusion.enabled=false`; a request for it then fails with a message naming the setting).

- **Panel** (`FusionPanel`): the roles of `cluster.fusion.panel` (default `brainiac,plan,review`),
  each on its role's first healthy backend through `gate.BackgroundChat`, so every call waits in
  its node's gate at `cluster.fusion.priority` (default `background`: a chat is served first). A
  node and model named twice is asked once. Members get the question alone: no session history,
  tools or retrieval, thinking off, at most `cluster.fusion.max-tokens` (1500).
- **Cloud member**: `cluster.fusion.cloud-member` is a chain as in `cluster.cloud.verify-chain`
  (`groq`, `openrouter:<model>`); it is asked only when the chain is ready, through `CloudGate`
  like every call off the LAN (see `cloud.md`). Blank (the default): none.
- **Left out**: a member that fails, answers nothing or has not answered within
  `cluster.fusion.member-timeout` (PT3M, counted from the start of the panel).
- **Judge** (`agents.FusionJudge`): the strong model's streaming bean with its own instructions and
  no memory, tools or retrieval. It gets the question and the answers under neutral headings
  (`=== Answer 1 ===`), writes the answer, and ends with "Where the panel disagreed". It is not
  `AnswerVerifier`: that pass is not streamed and falls back to a critic with an 8K window.
- **Fallbacks, each said in the answer's first line**: fewer than two answers, or the art or music
  server holding a model (`ArtSwap.holding()` / `MusicSwap.holding()`), give the plain brainiac
  answer (`StrongAnswerService`).
- **Output**: streamed, a `>` line as each member answers or is left out, then the judge's answer
  as it is written, then a note of how many answered and who. Unstreamed, the progress lines are
  left out. The judge's answer is recorded in the session.

Cost: the panel occupies every machine it names until its slowest member is done, then brainiac
for the judge. Whether it beats brainiac alone has not been measured; it stays off until it has.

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
