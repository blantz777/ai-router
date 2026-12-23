# Streaming and the one chat flow

Reference for the router, moved out of `CLAUDE.md` (Ai-router#46). A section named in quotes
that isn't in this file is found through the table "Reference by topic" in `CLAUDE.md`.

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
`net.blantz:frontend-protocols`) removes these before the prompt reaches any model to prevent
20 KB+ prompt bloat.
