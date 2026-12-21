# Cloud gate

Reference for the router, moved out of `CLAUDE.md` (Ai-router#46). A section named in quotes
that isn't in this file is found through the table "Reference by topic" in `CLAUDE.md`.

## Cloud gate: privacy switch, budget, escalation

Every chat call that would leave the LAN goes through `cloud/CloudGate` (settings
`cluster.cloud.*` in `application.properties`): Groq, Gemini and Anthropic (`setCloudGate` wraps
each service's `CloudChatProvider` in a `GatedChatProvider`) and `ProxyService` (cloud-type
`backends[*]`, plus an Ollama backend or vision passthrough whose host is off the LAN, via
`CloudGate.guard`). A URL whose host resolves only to loopback, link-local, site-local or IPv6 ULA
addresses is never gated; one that doesn't resolve is treated as cloud. (`UrlGuard.isLocal`,
narrow on purpose: a doubtful range taken for local would let a call out uncounted. What may be
fetched for a model is the wider `GuardedFetcher.internal`.)

- **Privacy switch** — `cluster.cloud.enabled=false` (the default): nothing leaves the LAN. A
  refused call throws `CloudBlockedException` before any connection: the brainiac provider falls
  back to the local StrongAgent (one INFO line), verification uses Critic 1 instead of Groq
  (`GroqService.isBlocked()`), escalation is skipped, and the `groq`/`gemini`/`anthropic` aliases
  answer with the reason.
- **Budget** — `daily-budget-usd` (2.00; 0 = no cap) per local calendar day. Cost = tokens ×
  `prices[<model prefix>]` (USD per million, `"input,output"`; longest prefix wins; else
  `default-price`, deliberately high). Tokens come from the reply's `usage` (cloud-chat's
  `CloudChatResponse.inputTokens/outputTokens`; Ollama's `prompt_eval_count`/`eval_count`), or
  are estimated at 4 characters a token. A call's cost is known only after it returns, so the last
  call of a day can overshoot; the next is refused.
- **Log** — one INFO line and one JSON line per call in `log-file`
  (`~/ai-env/router/cloud-calls.jsonl`): time, provider, model, reason, tokens, estimated?, cost,
  ms, error. Never the prompt or answer. Read back at startup to restore today's spend and the
  latest 20 calls (`GET /api/cloud/status`). The reason comes from `CloudGate.because(reason, …)`:
  `requested` (a cloud alias), `brainiac-provider`, `verify` (Groq), `verification-flagged`,
  `registry-model` (`ProxyService.forward`), `vision`.
- **Escalation** — when the verifier flags a local StrongAgent answer, `StrongAnswerService` asks
  `escalate-to` (`anthropic` by default; `gemini`, `groq`, `none`) for a fresh answer to the
  prompt, without session history (the session already holds the turn). Non-streamed: it replaces
  the local answer (`AnswerVerifier.apply(…, escalate)`), and the correction pass runs only if the
  escalation is unavailable, fails or answers blank. Streamed: after the "Verification notes" the
  cloud answer is appended as "Second opinion from Claude". Needs the provider's key and the gate
  open. "Hard tasks" escalate by routing: `cluster.brainiac.provider` sends every brainiac answer
  to a cloud provider, and the aliases send one request.

`web_search` and `fetch_page` are not chat calls and are not gated (SearXNG on mini3 queries the
web on the router's behalf).
