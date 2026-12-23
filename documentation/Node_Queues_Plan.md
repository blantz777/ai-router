# Enhancement #9: per-model queues and concurrency limits

Plan, 2026-11-15; revised 2026-11-20 after measuring the nodes (see "What the nodes can do").

**Status (2026-11-21):** steps 1–4, 6 and 8 are done and deployed (`f17a2c0`): defiant's Ollama
settings, the router's gates with its own calls through them, the pass-through, metrics, the
dashboard and the docs. Step 5 (git-agent through the pass-through at `background`) is built in
git-agent; left: its deploy and the live check during a `create_app`. Step 7 moved to Ai-router#8
(fixed and closed). The code is `net.blantz.airouter.gate`; see "Node
gates" in `documentation/reference/backends.md`. The router gates every Ollama call, and git-agent goes through it
too.
Changed in the revision: the limit is per model on a node, not per node. Only defiant gets more
than one slot per model. The M1 Ultra 64 and the M2 Max stay at one request per model. The M2 Max
can't keep a slot for vision, so vision gets priority in the line instead.

## The problem

Every model node runs Ollama, and nothing in the cluster controls how many requests reach a model
at once:

- The router calls Ollama from several places (LangChain4j models from `OllamaModelFactory`,
  `ProxyService`, `FastStreamService`, `GenerateImageTool`), none limited.
- git-agent calls the M1 Ultra 64 (planner, coder) and the M2 Max (critics) directly, so the router
  never sees that traffic.
- Every node runs Ollama on its defaults (all three log `OLLAMA_NUM_PARALLEL:1`,
  `OLLAMA_MAX_LOADED_MODELS:0`). Requests beyond what a model can take wait inside Ollama, with no
  order and no visibility.

So a chat from Spock or Claude Code waits behind a `create_app` coder call, and a Recipe Helper
vision call waits behind git-agent's critics (both use `qwen3.6:35b-mlx` on the M2 Max). Nothing
shows the line, and a caller can't tell a busy node from a slow one.

Found while looking (separate, small): defiant had `qwen3-coder` loaded at a 32k context while
`cluster.num-ctx.complete` is 8192, so some client loads it with another `num_ctx` and Ollama reloads
it on every switch. Find the client and align it.

## What the nodes can do (measured 2026-11-20, Ollama 0.40.16 everywhere)

| Node | Memory | Runner | Models (held after use) | Requests at once |
|---|---|---|---|---|
| defiant `ultra128` | 128 GB | llama-server (`-np`, today 1 sequence) | `gpt-oss:120b` 64 GB @32k, `qwen3.5:4b` 4.2 GB @16k | `OLLAMA_NUM_PARALLEL` per model: room for 4 |
| `ultra64` (10.0.1.246) | 64 GB; GPU budget 51.8 GiB | MLX | `qwen3.6:35b-mlx` and `qwen3.8:27b-mlx`, ~29 GiB each (peaks 34) | 1 per model |
| `m2max` (10.0.1.247) | 32 GB; GPU budget ~25 GiB; whisper in Docker (7.75 GiB VM) | MLX | `qwen3.6:35b-mlx` 20.5–22.8 GiB | 1 |
| `image` (defiant :11435) | shared with defiant | Ollama 0.32.5 | `x/flux2-klein:4b` | 1 |

- **The MLX runner runs one request at a time per model.** Two concurrent `/api/generate` calls
  to the M2 Max were both handed to its runner, which ran them strictly one after the other. The
  binary says "only batch size 1 is supported" in its sampler. So `OLLAMA_NUM_PARALLEL` most likely
  does nothing for MLX models. Not tested with the setting raised (that needs an Ollama restart);
  recheck after an Ollama upgrade.
- **The two MLX nodes have no memory to spare.** On the M1 Ultra 64 the two runners grow from 17.2 /
  20.5 GiB at load to ~29 GiB each with use (MLX's prompt cache), more than the 51.8 GiB GPU
  budget together. It had used 9.3 of 10 GB of swap, with about 1.4 TB swapped out over 6 days. The
  M2 Max had used 2.7 of 3 GB of swap, with ~0.3 GB free. More sequences per model would make both
  worse even if the runner took them.
- **Separate follow-up:** the M1 Ultra 64's swapping may be part of why `create_app` is slow.
  Options: a smaller `num_ctx` for plan/code, a cap on the MLX cache, or not keeping both models
  loaded. Measure with node exporter (#7) first.

## The design

```
 Spock / Claude Code ─┐                    ┌─ ultra128: gpt-oss:120b ×4, qwen3.5:4b ×4, …  ─► Ollama
 mealie-helper ───────┤                    ├─ ultra64:  qwen3.6:35b-mlx ×1, qwen3.8:27b-mlx ×1 ─► Ollama
 router routes ───────┼─► router ─► gates ─┼─ m2max:    qwen3.6:35b-mlx ×1 (vision first)   ─► Ollama
 git-agent ───────────┘  /ollama/<node>/   └─ image:    x/flux2-klein:4b ×1                 ─► Ollama
   (background)
```

**One gate per model on a node** (`NodeGate`, keyed by node id and model name): at most `slots`
requests in flight for that model; the rest wait in a line ordered by priority, then arrival. A
node's gates are independent: on the M1 Ultra 64 a planner call and a coder call run side by side,
as they do today. A request waits at most `max-wait`; past that the caller gets a clear "node busy"
error (HTTP 503 with the node, the model and the line's length) instead of hanging.

The model comes from the call: the router's own calls know it, and the pass-through reads `model`
from the request body. A gate is created the first time a model is seen on a node.

**Priorities**, highest first:

| Priority | Who | How it's marked |
|---|---|---|
| `interactive` | chat from Spock, Claude Code, any client of the router's chat APIs | the default for the router's own routes |
| `vision` | vision requests (Recipe Helper, vision route) | the vision route |
| `background` | git-agent (all tools), autocomplete, the router's own background jobs | header `X-Cluster-Priority: background` on the pass-through; set in code for the router's own |

Within a priority, first come, first served. A request that has waited longer than
`starvation-after` is treated as `interactive`, so background work isn't starved.

**Vision on the M2 Max: priority, not a reserved slot.** The 2026-11-15 decision (keep one M2 Max
slot for vision) needs a second slot, and the M2 Max has only one. Instead, vision goes ahead of
every queued critic call. A recipe still waits for a critic call that is already running; critic
calls took 1–3 minutes in the logs. Open option, not decided: the same model, `qwen3.6:35b-mlx`, is
also loaded on the M1 Ultra 64 as the planner. A vision call that would wait on the M2 Max could
run there when that gate is free. That trades the planner's slot for a faster recipe, on a node that's
already swapping.

**One way onto each node: the pass-through.** The router serves an Ollama-compatible endpoint per
node, `http://defiant.blantz.net:8080/ollama/<node>/api/*` (`/api/chat`, `/api/generate`,
`/api/tags`, `/api/ps`, `/api/show`, `/api/embed`). It forwards the request body and streams the
response back unchanged (NDJSON chunks flushed as they arrive), inside the gate of the body's model.
`/api/tags`, `/api/ps` and `/api/show` skip the gate: they're instant and the health checks use them.

- **git-agent** points `ollama.base-url` / `ollama.critic-base-url` at the pass-through and sends
  `X-Cluster-Priority: background` (LangChain4j's `customHeaders`). Nothing else in git-agent
  changes. In `cluster.properties`: `cluster.ollama.ultra64.gateway-url` etc., which git-agent
  imports.
- **The router's own calls** go through the same gates in-process (no HTTP hop). As built:
  `NodeGates.acquire(url, model, priority)` returns a permit, closed when the call and its stream
  end, around the calls in `ProxyService` (vision at `vision`), `FastStreamService`,
  `NativeToolService`, `CompletionService` (at `background`) and `GenerateImageTool`. The
  LangChain4j models from `OllamaModelFactory` get `GatedHttpClient` (`httpClientBuilder`), which
  reads the model from the request body and frees a stream's slot when it closes or fails. A
  URL that isn't a node's (cloud backends, Apple's `fm serve`) passes without a gate.
- **Limits as built:** a pass-through client that disconnects while it waits keeps its place
  until admitted. The first failed write then closes the call to Ollama and frees the slot,
  because a blocked servlet thread can't see the disconnect. A slot held longer than
  `cluster.gate.max-hold` (1 h) is taken back with a warning, a safety net for a caller that
  never closes its permit. Model names come from request bodies, so each name a client sends
  adds a gate entry and its gauges. That's fine on the LAN, but a cap is worth adding if the
  pass-through is ever exposed more widely.
- **Anything else** that should be limited (an IDE plugin, a script) uses the pass-through URL.
  The nodes stay reachable directly; the gates only cover what goes through them.

## Configuration

Per node, in `cluster.properties` (the router and git-agent read it):

| Key | Value | |
|---|---|---|
| `cluster.node.<id>.slots-per-model` | `ultra128=4`, `ultra64=1`, `m2max=1`, `image=1` | requests in flight per model; equal to `OLLAMA_NUM_PARALLEL` on llama-server nodes, 1 on MLX nodes |
| `cluster.node.<id>.max-in-flight` | unset (no cap) | optional cap across a node's models, a lever if the M1 Ultra 64's swapping gets worse with both models busy |
| `cluster.node.<id>.max-wait` | `PT10M` (`PT2M` for `ultra128`) | longest wait in line before "node busy" |
| `cluster.gate.starvation-after` | `PT5M` | a waiting request is promoted to `interactive` after this |
| `cluster.gate.max-hold` | `PT1H` | a slot held this long is taken back (safety net) |
| `cluster.ollama.<id>.gateway-url` | `http://defiant.blantz.net:8080/ollama/ultra64` | what git-agent calls |

Node ids are the existing `cluster.ollama.<id>.url` names: `ultra128`, `ultra64`, `m2max`, `image`.

## Steps

1. **Defiant's capacity (done 2026-11-20).** `OLLAMA_NUM_PARALLEL=4`,
   `OLLAMA_MAX_LOADED_MODELS=3` and `OLLAMA_KEEP_ALIVE=-1` for the Ollama app, from the login agent
   `Ai-router/deploy/net.blantz.ollama-env.plist`. It sets the variables and then restarts the app,
   because a plain `setenv` agent loses the race with the app's own login start. That's why the old
   `ollama_env.plist` (replaced) never got KEEP_ALIVE through. The app refuses an AppleScript quit,
   so the agent sends SIGTERM. After the restart: gpt-oss:120b on llama-server `-c 131072 -np 4`,
   64 GB at 100% GPU, no swap. The image instance pins itself to 1 (`net.blantz.ollama-image.plist`).
   **No change on the M1 Ultra 64 or the M2 Max.**
2. **`NodeGate` in the router**: per-model gates, the priority line, max wait, starvation
   promotion, the optional node cap; cancellation frees the slot (a client that disconnects while
   waiting leaves the line).
3. **The router's own calls through it**: `OllamaModelFactory`'s models (an `HttpClient` decorator),
   `ProxyService`, `FastStreamService`, `GenerateImageTool`. Priority from the route: vision route →
   `vision`, completions → `background`, everything else `interactive`.
4. **The pass-through** `/ollama/<node>/api/*` with streaming, the priority header, the model from
   the body, and 503 on a timeout; `/api/tags`, `/api/ps` and `/api/show` ungated.
5. **git-agent through the pass-through**: gateway URLs in `cluster.properties`, `customHeaders` on
   its four models; deploy git-agent after the router.
6. **Visibility**: per gate, slots in use, the line's length per priority and the longest current
   wait:
   - on the router dashboard, on each Ollama node's card, one row per model (`GET /api/gates`,
     polled with `/api/status`; a card names its node with `dashboard.services[N].gate`);
   - in Prometheus, following `cluster-build/docs/Observability_Plan.md`:
     `router.chat.in.flight{node}` (the node's gates summed, group 2 of that plan),
     `router.gate.active{node, model}`, `router.gate.waiting{node, model, priority}`,
     `router.gate.oldest.wait{node, model}` (seconds),
     `router.gate.wait{node, model, priority, outcome}` (timer; outcome: ran / timeout / cancelled),
     which the router already serves at `/actuator/prometheus`.
7. **Split into Ai-router#8 (2026-11-21).** The `qwen3-coder` context mismatch: find which client loads it at 32k and align it with
   `cluster.num-ctx.complete`. Same kind, found 2026-11-20: `GenerateImageTool.enhanceImagePrompt`
   calls the fast model with `num_ctx` 2048 while it is loaded at 16384 (`cluster.num-ctx.fast`), so
   each image prompt enhancement probably reloads the fast model.
8. **Docs**: Ai-router's CLAUDE.md (the gates, the pass-through, the keys), git-agent's CLAUDE.md
   (its URLs), the workspace CLAUDE.md (topology paragraph, and that the MLX nodes take one request
   per model), `cluster.properties` comments.

## Testing

- Unit tests for `NodeGate`: the slot count per model, two models on one node running side by side,
  the node cap, priority order (vision ahead of queued background), first-come within a priority,
  max wait (503), starvation promotion, a cancelled waiter leaving the line, a stream holding its
  slot until it ends.
- The pass-through against a stub Ollama: body forwarded, the model read from it, NDJSON streamed
  chunk by chunk, headers, `/api/tags` ungated, 503 shape.
- The 95% coverage gate holds.
- **Live check** after deploying: start a `create_app`; meanwhile send a chat (Spock) and a Recipe
  Helper vision request, and watch the dashboard. The chat goes ahead of git-agent's queued coder
  calls. The vision call goes ahead of queued critic calls and waits at most for the one running.
  The M2 Max never runs two requests at once.

## Size and order

Medium, about the size of #6's deploy half. Step 1 is yours (defiant only) and comes first, since
defiant's slot count comes from it; the MLX nodes' counts are known. Steps 2–4 are the bulk (the gate
and the streaming pass-through need the most care), then 5–6; 7 is independent and small.
