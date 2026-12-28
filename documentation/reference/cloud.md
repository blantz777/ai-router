# Cloud gate

Reference for the router, moved out of `CLAUDE.md` (Ai-router#46). A section named in quotes
that isn't in this file is found through the table "Reference by topic" in `CLAUDE.md`.

## Cloud gate: privacy switch, budget, escalation

Every chat call that would leave the LAN goes through `cloud/CloudGate` (settings
`cluster.cloud.*` in `application.properties`): Groq, Gemini, Anthropic and OpenRouter (`setCloudGate` wraps
each service's `CloudChatProvider` in a `GatedChatProvider`) and `ProxyService` (cloud-type
`backends[*]`, plus an Ollama backend or vision passthrough whose host is off the LAN, via
`CloudGate.guard`). A URL whose host resolves only to loopback, link-local, site-local or IPv6 ULA
addresses is never gated; one that doesn't resolve is treated as cloud. (`UrlGuard.isLocal`,
narrow on purpose: a doubtful range taken for local would let a call out uncounted. What may be
fetched for a model is the wider `GuardedFetcher.internal`.)

- **Privacy switch** — `cluster.cloud.enabled=false` (the default): nothing leaves the LAN. A
  refused call throws `CloudBlockedException` before any connection: the brainiac provider falls
  back to the local StrongAgent (one INFO line), verification uses Critic 1 instead of the verify
  chain (`CloudChain.available`), escalation is skipped, and the
  `groq`/`gemini`/`anthropic`/`openrouter` aliases answer with the reason.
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
  `requested` (a cloud alias), `brainiac-provider`, `verify` (the verify chain), `verification-flagged`,
  `registry-model` (`ProxyService.forward`), `vision`.
- **Escalation** — when the verifier flags a local StrongAgent answer, `StrongAnswerService` asks
  the escalate chain (`escalate-chain`, or `escalate-to` alone when that is blank: `anthropic` by
  default; `gemini`, `groq`, `openrouter`, `none`) for a fresh answer to the
  prompt, without session history (the session already holds the turn). Non-streamed: it replaces
  the local answer (`AnswerVerifier.apply(…, escalate)`), and the correction pass runs only if the
  escalation is unavailable, fails or answers blank. Streamed: after the "Verification notes" the
  cloud answer is appended as "Second opinion from Claude" (the provider that answered). Needs the provider's key and the gate
  open. "Hard tasks" escalate by routing: `cluster.brainiac.provider` sends every brainiac answer
  to a cloud provider, and the aliases send one request.

`web_search` and `fetch_page` are not chat calls and are not gated (SearXNG on mini3 queries the
web on the router's behalf).

## Cloud chains: failover, cooldowns, free allowances (Ai-router#54)

A cloud call used to work or fall back to local. Now three uses ask a **chain** of providers in
order until one answers (`cloud/CloudChain`): the fact-check and rewrite of a local brainiac
answer (`cluster.cloud.verify-chain`), the second answer to a flagged one
(`cluster.cloud.escalate-chain`, blank = `escalate-to` alone), and `cluster.brainiac.provider`,
which may be a chain too. The gate is unchanged: with it shut no chain has a member, and the
local path runs (Critic 1 for the check, the StrongAgent for the answer).

- **A chain** is a comma-separated setting; each entry is a provider (`groq`, `gemini`,
  `anthropic`, `openrouter`) or `provider:model` (`openrouter:z-ai/glm-5.3:free`). A bare
  provider uses its own configured model. The providers are the `CloudModel` beans (`GroqService`,
  `GeminiCloudService`, `AnthropicCloudService`, `OpenRouterService`).
- **Passed over without a call**: a member whose provider has no key, one that is parked, and
  one whose free allowance for the day is used.
- **Followed by the next**: a member whose call fails (any error) or answers nothing. Only the
  gate's refusal (`CloudBlockedException`) ends a chain at once. When no member answers,
  `CloudChainException` says what became of each; the verifier then asks Critic 1, and the
  brainiac provider falls back to the StrongAgent.
- **Parking** (`cloud/CloudLimits`, fed by every gated call through `GatedChatProvider`; in
  memory only). A failure parks the model, or the whole provider, for the time the reply asked
  (`Retry-After`, else `x-ratelimit-reset-requests`), never under 1 s or over 24 h. When the
  reply didn't say: 429 → `cooldown.busy` (PT1M), or `cooldown.daily` (PT1H) when its message
  names a daily limit ("per day", "daily", RPD, TPD); 5xx, a timeout, no first token or a broken
  connection → `cooldown.error` (PT1M); 401/403 → the whole provider for `cooldown.refused`
  (PT1H); 402 → the whole provider, and 404 → the model, for `cooldown.gone` (PT24H). Any other
  4xx parks nothing (the request's own fault). An answer whose headers say no requests are left
  (`x-ratelimit-remaining-requests: 0`, as Groq sends) parks the model until they are back; any
  other answer clears the model's park. The direct aliases are not held back by a park, but
  their calls report here too.
- **Free allowances** (`cluster.cloud.limits[<provider>:<model>]="requests,tokens"` per local
  day, `0` = not counted, `*` for any run of characters, longest fitting key wins). The models
  that fit one key share its allowance (`openrouter:*:free` is OpenRouter's one daily allowance
  across its free models). Counted from the gate's per-model tally of answered calls
  (`CloudGate.usage()`, restored from `cloud-calls.jsonl` at startup; a failed call is not
  counted).
- **First-token limit** (`cluster.cloud.first-token-timeout`, PT20S; PT0S = none). Groq, Gemini
  and OpenRouter (the OpenAI-compatible providers) then answer as a stream, which cloud-chat puts
  back together (`OpenAiCompatibleChatProvider.withFirstTokenTimeout`): a host that takes the
  request and says nothing is given up on after the limit, and the chain moves on. Thinking
  counts as saying something. Never applied to a LAN host (`CloudGate.firstTokenFor`): a local
  model may be loading. Anthropic has no such limit (its provider is not streamed). Nothing here
  is streamed to the client: a cloud answer still arrives in one piece.
- **Seeing it**: `GET /api/cloud/status` adds `usage` (answered calls and tokens today by
  provider and model) and `parked`; `GET /api/cloud/chains` lists the verify and escalate
  chains' members in order with `ready` and, when not, `why` ("has no key", "is parked until
  18:23:15 (busy)", "has used today's free requests (100 of 100)"). The log has one WARN per
  member that failed and one INFO when a later member answered.

### OpenRouter

`OpenRouterService` (`openrouter.*`; the key is `~/.config/ai-secrets/openrouter.api-key`): one
key for many hosted models, free ones among them (ids ending `:free`). Also the `openrouter`
alias, which asks `openrouter.model`.

- The free models are of other families than the cluster's own, which is what a second opinion
  needs; Groq serves mostly the models we run ourselves.
- They are **often busy for a few seconds** (429 "temporarily rate-limited upstream" with a
  `Retry-After` of 1 to 5 s), hence three of them in the verify chain and a cheap paid one last.
- They **think before they answer**: with too few tokens the answer comes back empty. The check
  asks for 2,000 (`AnswerVerifier.VERIFY_MAX_TOKENS`); `openrouter.max-tokens` (8000) is the
  floor for anything OpenRouter is asked.
- **Privacy**: the free models are served on the condition that prompts may be used for
  training. `openrouter.data-collection=deny` (sent as `provider.data_collection`) leaves only
  hosts that keep no prompts, and the free models then answer 404 ("No endpoints found matching
  your data policy"), which parks them for a day. Blank leaves it to the account's settings.
- The models in the default chain were chosen on 2026-12-27 (notes on Ai-router#54); free tiers
  change without notice, so a model that has gone shows as parked with "HTTP 404" in
  `/api/cloud/chains`.
