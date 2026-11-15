# Enhancement #9: per-node queues and concurrency limits

Plan, 2026-11-15. Not started. Decided so far: one gate per model node in the router, which
git-agent goes through too; one slot on the M2 Max kept for vision.

## The problem

Every model node runs Ollama, and nothing in the cluster controls how many requests reach a node
at once:

- The router calls Ollama from several places (LangChain4j models from `OllamaModelFactory`,
  `ProxyService`, `FastStreamService`, `GenerateImageTool`), none limited.
- git-agent calls the M1 Ultra 64 (planner, coder) and the M2 Max (critics) directly, so the router
  never sees that traffic.
- Ollama runs on defaults on the M1 Ultra 64 and the M2 Max (no `OLLAMA_NUM_PARALLEL`,
  `OLLAMA_MAX_LOADED_MODELS` or `OLLAMA_MAX_QUEUE`; defiant's not checked). It picks its own parallel
  slots per model and quietly queues anything beyond them.

So a chat from Spock or Claude Code waits behind a `create_app` coder call, a Recipe Helper vision
call waits behind git-agent's two critics (all three share `qwen3.6:35b-mlx` on the M2 Max), nothing
shows the waiting line, and a caller can't tell a busy node from a slow one.

Found while looking (separate, small): defiant had `qwen3-coder` loaded at a 32k context while
`cluster.num-ctx.complete` is 8192, so some client loads it with another `num_ctx` and Ollama reloads
it on every switch. Find the client and align it.

## The design

```
 Spock / Claude Code ─┐
 mealie-helper ───────┤                    ┌─ gate ultra128 (defiant :11434) ─► Ollama
 router routes ───────┼─► router ─► gate ──┼─ gate ultra64  (10.0.1.246)     ─► Ollama
 git-agent ───────────┘  /ollama/<node>/   ├─ gate m2max    (10.0.1.247)     ─► Ollama  (1 slot kept for vision)
   (background)                            └─ gate image    (defiant :11435) ─► Ollama
```

**One gate per node** (`NodeGate`, by node id): at most `slots` requests in flight; the rest wait in
a line ordered by priority, then arrival. A request waits at most `max-wait`; past that the caller
gets a clear "node busy" error (HTTP 503 with the node and the line's length) instead of hanging.

**Priorities**, highest first:

| Priority | Who | How it's marked |
|---|---|---|
| `interactive` | chat from Spock, Claude Code, any client of the router's chat APIs | the default for the router's own routes |
| `vision` | vision requests (Recipe Helper, vision route) | the vision route |
| `background` | git-agent (all tools), autocomplete, the router's own background jobs | header `X-Cluster-Priority: background` on the pass-through; set in code for the router's own |

Within a priority, first come, first served. A request that has waited long (say twice `max-wait`
/ 2) is not starved: once it passes `starvation-after` it is treated as `interactive`.

**One slot kept for vision on the M2 Max** (decided 2026-11-15): with `slots=N` there, critics and
other non-vision work may hold at most N−1; the last slot only ever runs vision. A recipe never waits
behind a whole code review.

**One way onto each node: the pass-through.** The router serves an Ollama-compatible endpoint per
node, `http://defiant.blantz.net:8080/ollama/<node>/api/*` (`/api/chat`, `/api/generate`,
`/api/tags`, `/api/ps`, `/api/show`, `/api/embed`), forwarding the request body and streaming the
response back unchanged (NDJSON chunks flushed as they arrive), inside the node's gate. `/api/tags`
and `/api/ps` skip the gate (they're instant and the health checks use them).

- **git-agent** points `ollama.base-url` / `ollama.critic-base-url` at the pass-through and sends
  `X-Cluster-Priority: background` (LangChain4j's `customHeaders`). Nothing else in git-agent
  changes. In `cluster.properties`: `cluster.ollama.ultra64.gateway-url` etc., which git-agent
  imports.
- **The router's own calls** go through the same gate in-process (no HTTP hop): a small
  `NodeGate.run(node, priority, call)` around `ProxyService`, `FastStreamService` and
  `GenerateImageTool`'s calls, and an `HttpClient` decorator handed to LangChain4j's
  `OllamaChatModel` builder (`httpClientBuilder`) for the models from `OllamaModelFactory`. A
  streaming call holds its slot until the stream ends or the client goes away.
- **Anything else** that should be limited (an IDE plugin, a script) uses the pass-through URL.
  The nodes stay reachable directly; the gate only covers what goes through it.

## Configuration

Per node, in `cluster.properties` (the router and git-agent read it):

| Key | Example | |
|---|---|---|
| `cluster.node.<id>.slots` | `ultra128=4`, `ultra64=2`, `m2max=3`, `image=1` | requests in flight; equal to the node's `OLLAMA_NUM_PARALLEL` |
| `cluster.node.<id>.reserved-vision` | `m2max=1` | slots only vision may use |
| `cluster.node.<id>.max-wait` | `PT10M` (`PT2M` for `ultra128`'s fast model) | longest wait in line before "node busy" |
| `cluster.gate.starvation-after` | `PT5M` | a waiting request is promoted to `interactive` after this |
| `cluster.ollama.<id>.gateway-url` | `http://defiant.blantz.net:8080/ollama/ultra64` | what git-agent calls |

Node ids are the existing `cluster.ollama.<id>.url` names: `ultra128`, `ultra64`, `m2max`, `image`.

## Steps

1. **Node capacity (you, on each Mac).** Choose `OLLAMA_NUM_PARALLEL` and
   `OLLAMA_MAX_LOADED_MODELS` per node from its memory and the models it keeps loaded; parallel slots
   multiply each model's context memory (the 4B fast model already uses 13 GB at a 16k context). Set
   them for the Ollama app (`launchctl setenv` plus a login item, or the app's own settings) and
   restart Ollama; record the values as `cluster.node.<id>.slots`. A starting point to measure from:
   defiant 4 (fast, brainiac and the completion model), M1 Ultra 64 2 (planner, coder), M2 Max 3
   (two critics plus vision), image 1.
2. **`NodeGate` in the router**: the per-node limiter, priority line, vision reservation, max wait,
   starvation promotion; cancellation frees the slot (a client that disconnects while waiting leaves
   the line).
3. **The router's own calls through it**: `OllamaModelFactory`'s models (an `HttpClient` decorator),
   `ProxyService`, `FastStreamService`, `GenerateImageTool`. Priority from the route: vision route →
   `vision`, completions → `background`, everything else `interactive`.
4. **The pass-through** `/ollama/<node>/api/*` with streaming, the priority header, and 503 on a
   timeout; `/api/tags` and `/api/ps` ungated.
5. **git-agent through the pass-through**: gateway URLs in `cluster.properties`, `customHeaders` on
   its four models; deploy git-agent after the router.
6. **Visibility**: per node, slots in use, the line's length per priority and the longest current
   wait:
   - on the router dashboard, on each Ollama node's card (`/api/nodes`, polled with `/api/status`);
   - in Prometheus (`cluster_gate_active`, `cluster_gate_waiting`, `cluster_gate_wait_seconds`),
     which the router already serves.
7. **The `qwen3-coder` context mismatch**: find which client loads it at 32k and align it with
   `cluster.num-ctx.complete`.
8. **Docs**: Ai-router's CLAUDE.md (the gate, the pass-through, the keys), git-agent's CLAUDE.md
   (its URLs), the workspace CLAUDE.md (topology paragraph), `cluster.properties` comments.

## Testing

- Unit tests for `NodeGate`: the slot count, priority order, first-come within a priority, the
  vision reservation (non-vision never takes the last M2 Max slot; vision may use any free one),
  max wait (503), starvation promotion, a cancelled waiter leaving the line, a stream holding its
  slot until it ends.
- The pass-through against a stub Ollama: body forwarded, NDJSON streamed chunk by chunk, headers,
  `/api/tags` ungated, 503 shape.
- The 95% coverage gate holds.
- **Live check** after deploying: start a `create_app`; meanwhile send a chat (Spock) and a Recipe
  Helper vision request, and watch the dashboard: the chat and the vision call go ahead of
  git-agent's queued coder and critic calls, and the M2 Max never runs three critics at once.

## Size and order

Medium, about the size of #6's deploy half. Step 1 is yours and comes first, since the slot counts
come from it. Steps 2–4 are the bulk (the gate and the streaming pass-through need the most care),
then 5–6; 7 is independent and small.
