# Cluster Architecture Note: Second M1 Ultra (128GB) — Dedicated StrongAgent Node

> **Archived 2026-11-10 — done.** The 128GB M1 Ultra (10.0.0.247) arrived and has hosted the router, the fast model and StrongAgent (`gpt-oss:120b`) since 2026-10-27. Kept for the rationale.

**Status:** Proposal — hardware purchase still pending. **Phase 0 (see below) is done.**
**Scope:** AI-router personal inference cluster
**Context:** Builds directly on `cluster-m2-ultra-consolidation.md` (the existing M1 Ultra 64GB
decision record). This document does not revisit or reverse anything decided there — it proposes
the next incremental hardware step.

-----

## Update — 2026-07-03: Phase 0 model swap done on existing hardware

Before any new hardware, the cheap step this doc originally flagged ("try a faster/better model on
the existing 64GB Ultra first") has been executed:

- Ollama on the M1 Ultra (and M2 Max) was upgraded to a version with the native MLX backend
  (32GB+ unified memory requirement — both nodes qualify).
- `ultra-strong` and `ultra-plan` (`backends.properties`) were switched from `qwen3:32b` to
  **`qwen3.6:35b-mlx`** — an MLX-quantized MoE model (~3B active params/token, vs. the old
  model's fully-dense 32B-active). Manually tested against the prior model and confirmed as a good
  swap before committing.
- `ultra-code` (`qwen2.5-coder:32b`) is unchanged.

This directly addresses the "why brainiac specifically" section below on two fronts at once:
throughput (MoE active-param reduction + MLX backend, stacked) and tool-call quality (`qwen3.6`
is specifically tuned for agentic/tool-use tasks, which is exactly StrongAgent's differentiator).
**This may reduce or remove the case for the second physical Ultra** — re-assess the rest of this
document against real traffic on `qwen3.6:35b-mlx` before spending on new hardware. The model
comparison table and recommendation below (`gpt-oss:120b` vs `qwen3:235b-a22b`) predate this swap
and have not been re-evaluated against `qwen3.6:35b-mlx` as a baseline.

-----

## Update — 2026-07-03: M2 Max critic model swap done, watch memory headroom

`macstudio-critic1`/`macstudio-critic2` (`backends.properties`) were also switched from
`qwen2.5:32b` to **`qwen3.6:35b-mlx`**, on the same reasoning as the Ultra swap above — Critic1 and
Critic2 always run in parallel against the same resident model, so the MoE's ~3B-active-per-token
footprint should meaningfully cut GPU/bandwidth contention between the two concurrent calls (a
bigger win here than for `brainiac`, which mostly serves one request at a time).

**This node has much less headroom than the Ultra.** The M2 Max is the **32GB** config, not 64GB,
and it already keeps `qwen2.5vl:7b` (`m2max-vision`) resident alongside the critic model. At
`qwen2.5:32b` (~20GB) + vision (~5–6GB), it was already running around ~25–26GB resident out of
32GB. `qwen3.6:35b-mlx` (~22GB) pushes that to ~27–28GB, leaving only ~4–5GB for OS + KV cache —
tight enough to risk macOS falling back to memory compression/swap under load.

Also unlike `brainiac`, the model's headline strength (agentic/tool-use benchmarks) doesn't map as
directly to the Critic role — Critics have no live tool-calling wired (only `StrongAgent` does),
so this swap is being justified mostly on the concurrency/bandwidth argument above, not on
tool-call quality.

**Status:** live; monitor for memory pressure under real load. Two fallback levers if it's tight,
in order of preference:
1. Drop `keep_alive: -1` on the `m2max-vision` role so `qwen2.5vl:7b` loads on demand instead of
   staying pinned — trades first-request vision latency for ~5–6GB of headroom.
2. Revert `macstudio-critic1`/`critic2` to `qwen2.5:32b` if (1) isn't enough or vision latency
   matters more than expected.

-----

## Summary

`10.0.1.246` (M1 Ultra 64GB) carries three roles — `brainiac` (StrongAgent, `qwen3.6:35b-mlx`),
`plan` (PlannerAgent, same `qwen3.6:35b-mlx` weights via `/think` vs `/no_think`), and `code`
(CoderAgent, `qwen2.5-coder:32b`). (Both `brainiac`/`plan` ran `qwen3:32b` until the Phase 0 swap
above.) Per `MODEL_ROUTING.md`, StrongAgent alone handles roughly 95% of query traffic. All three
roles share one Ollama process on one GPU — memory headroom is fine (~22GB free per the prior
design doc), but concurrent requests to different roles still queue behind each other on the same
compute queue, since nothing in the current setup differentiates concurrency beyond memory
residency. The MoE swap makes each individual request cheaper to serve, but doesn't change this
structural queuing — that's still the argument for a second node, below.

Adding a **second M1 Ultra with 128GB** and dedicating it to `brainiac` only:

- Removes StrongAgent — the highest-traffic, tool-calling-enabled agent — from contention with
  Plan and Code entirely.
- Frees the original M1 Ultra to run just `plan` + `code`, its lightest and most stable pairing.
- Opens the model ceiling for the one agent that actually benefits from it: 128GB comfortably
  fits either the MoE model the original consolidation doc earmarked for a 128GB node
  (`qwen3:235b-a22b`) or newer options that didn't exist when that doc was written.

**Exo / Thunderbolt memory pooling is still not used.** Nothing here changes that decision — see
`cluster-m2-ultra-consolidation.md` §6. Both TB4 Ultras (existing and new) stay independent Ollama
endpoints behind the router; RDMA-over-Thunderbolt requires Thunderbolt 5, which neither Mac Studio
has.

-----

## Current topology (unchanged by the second-Ultra proposal until executed)

| Role / backend id | Node | Model(s) | IP |
|---|---|---|---|
| `ultra-strong` (brainiac) | M1 Ultra 64GB | `qwen3.6:35b-mlx` (was `qwen3:32b`) | 10.0.1.246 |
| `ultra-plan` (plan) | M1 Ultra 64GB | `qwen3.6:35b-mlx` (was `qwen3:32b`) | 10.0.1.246 |
| `ultra-code` (code) | M1 Ultra 64GB | `qwen2.5-coder:32b` | 10.0.1.246 |
| `macstudio-critic1`/`critic2` (review) | M2 Max | `qwen3.6:35b-mlx` ×2 parallel | 10.0.1.247 |
| `m2max-vision` (vision) | M2 Max | `qwen2.5vl:7b` | 10.0.1.247 |
| `m4` (fast) | M4 Mac Mini (router host) | `qwen2.5:7b` | 10.0.1.251 |

(Source: `src/main/resources/backends.properties`, current as of this writing.)

-----

## Why `brainiac` specifically

`StrongAgent` is the only agent wired with live tool-calling
(`ClusterConfig.strongAgent()` passes `.tools(clusterMcpTools.llmTools())` — every other agent
routes tool use through the separate MCP-detection path in `ClusterService`). It also runs
chain-of-thought at `numCtx=32768`/`numPredict=4096` and triggers a FastAgent verification pass
after every response. It is simultaneously the busiest role and the one most sensitive to model
quality and tool-call reliability — the best return on dedicated hardware.

`plan` and `code` stay put: they already share the 64GB Ultra comfortably per the existing design
doc, and splitting them further has no clear benefit — `plan` in particular is literally the same
weights as today's `brainiac` (`qwen3.6:35b-mlx` with a `/think` toggle), so there is nothing to
gain by moving it alongside a different, larger `brainiac` model.

-----

## Model selection for the new node

The prior consolidation doc already flagged this option: *"The original plan targeted
`qwen3:235b-a22b` (Q3_K_M, ~103GB) for the M2 Ultra 128GB [...] there is no `qwen3:32b` [larger
dense option]."* That target is still valid and is the conservative pick. Since that note was
written, two developments change the calculus:

1. **Ollama 0.19 (March 2026)** added a native MLX backend for Apple Silicon Macs with 32GB+
   unified memory — 20–40% higher throughput than the old llama.cpp/Metal backend, no model
   change required. **Already done** on the existing 64GB Ultra and M2 Max (see Phase 0 update
   above); do the same on the new 128GB box regardless of which model ships on it.
2. New tool-calling-oriented MoE releases exist that didn't when the original doc was written.

| Candidate | Total / active params | Approx. weight footprint (Q4) | Fit in 128GB | Notes |
|---|---|---|---|---|
| **`qwen3:235b-a22b`** | 235B / 22B active | ~103–130GB | Tight — thin KV-cache headroom | The originally-planned target; strongest reasoning per the prior doc's own benchmarks note |
| **`gpt-oss:120b`** | ~120B total | ~60–65GB | Comfortable, room for bigger context | Called out repeatedly for clean, reliable tool-call output — directly relevant since StrongAgent is the one tool-calling agent |
| **Llama 4 Scout** | 109B / 17B active | ~58GB | Comfortable | Very long context ceiling if RAG-heavy StrongAgent queries ever need it |

**Recommendation: `gpt-oss:120b` as the default `brainiac` model**, not `qwen3:235b-a22b`. The
deciding factor is tool-call reliability, not raw reasoning benchmark score — StrongAgent is the
only agent that emits real tool calls, and a model well past its comfortable memory ceiling
(`qwen3:235b-a22b` leaves little KV-cache room at 128GB) risks exactly the kind of instability the
prior doc worked hard to avoid on the 64GB node. Keep `qwen3:235b-a22b` documented here as the
fallback/experiment path if `gpt-oss:120b`'s reasoning quality proves insufficient in practice —
pull both, A/B on real traffic, decide from data rather than spec sheets.

-----

## Target topology

| Role / backend id | Node | Model(s) | IP |
|---|---|---|---|
| `ultra2-strong` (brainiac) | **M1 Ultra 128GB (new)** | `gpt-oss:120b` | `<NEW_ULTRA_IP>` |
| `ultra-plan` (plan) | M1 Ultra 64GB | `qwen3.6:35b-mlx` | 10.0.1.246 |
| `ultra-code` (code) | M1 Ultra 64GB | `qwen2.5-coder:32b` | 10.0.1.246 |
| `macstudio-critic1`/`critic2` (review) | M2 Max | `qwen3.6:35b-mlx` ×2 parallel | 10.0.1.247 |
| `m2max-vision` (vision) | M2 Max | `qwen2.5vl:7b` | 10.0.1.247 |
| `m4` (fast) | M4 Mac Mini (router host) | `qwen2.5:7b` | 10.0.1.251 |

The `ultra-strong` entry (old `brainiac` on 10.0.1.246) becomes a commented-out cold fallback,
matching how the Mac Pro / 2018 Mini fallbacks are handled today.

-----

## Migration path

1. **Provision the new M1 Ultra 128GB.** Assign a static IP / DHCP reservation (fill in
   `<NEW_ULTRA_IP>` throughout this doc once known).
2. **Upgrade Ollama to 0.19+ on every node** (new Ultra, existing Ultra, M2 Max) and confirm the
   MLX backend is active — this is a free throughput win independent of the hardware purchase and
   should not wait for the rest of this plan.
3. **On the new Ultra:** set `OLLAMA_KEEP_ALIVE=-1`, then `ollama pull gpt-oss:120b` (and
   optionally `ollama pull qwen3:235b-a22b` for the A/B comparison).
4. **Update `backends.properties`:**
   - Add `ultra2-strong` (role `brainiac`, url `http://<NEW_ULTRA_IP>:11434`, model
     `gpt-oss:120b`).
   - Comment out the existing `ultra-strong` entry (role `brainiac` on 10.0.1.246), same pattern
     used for the Mac Pro / 2018 Mini fallbacks in the prior consolidation.
   - Leave `ultra-plan` and `ultra-code` untouched.
5. **Rebuild and redeploy** (`./gradlew bootJar`, `scp` + `./run.sh` per `CLAUDE.md`).
6. **Verify**, in order:
   - `curl http://<NEW_ULTRA_IP>:11434/api/generate` direct sanity check (model responds).
   - `POST /v1/chat/completions` with `"model":"brainiac"` (or `strong`) through the router — log
     should show `strongModel → gpt-oss:120b @ http://<NEW_ULTRA_IP>:11434`.
   - A prompt that actually exercises a registered MCP tool (e.g. one that triggers `web_search`)
     to confirm tool-call output from `gpt-oss:120b` parses correctly end-to-end — this is the
     main risk in this whole change and the reason to test it explicitly rather than assume.
   - `plan` and `code` paths unaffected — confirm they still resolve to 10.0.1.246 as before.
7. **Soak** for 24–48 hours before removing (rather than just commenting out) the old
   `ultra-strong` entry, consistent with the retirement pattern used for legacy nodes previously.

-----

## Considerations and trade-offs

- **New failure domain:** `brainiac` now depends on a machine that didn't exist before. Keep the
  commented-out `ultra-strong` (10.0.1.246, `qwen3.6:35b-mlx`) entry as a documented cold fallback
  for at least one soak cycle.
- **Tool-calling risk is the main unknown.** Everything else here is a capacity/throughput
  argument; whether `gpt-oss:120b` actually produces cleaner tool calls than `qwen3.6:35b-mlx` (the
  current baseline as of Phase 0, and itself an agentic/tool-oriented model) in this specific
  router's MCP flow is untested until step 6 above runs against real tools. The bar `gpt-oss:120b`
  needs to clear is higher than it was when this doc was first drafted.
- **No exo, no RDMA, no pooling.** Consistent with the standing decision — two independent
  endpoints, not a sharded cluster.
- **Ollama 0.19 MLX upgrade is decoupled from the hardware purchase.** Do it now, on the existing
  nodes, regardless of whether/when the new Ultra arrives.

-----

## Open questions

- Static IP for the new Ultra.
- Final call on `gpt-oss:120b` vs `qwen3:235b-a22b` — pending the A/B test in step 6.
- Whether `OLLAMA_NUM_PARALLEL` needs tuning on the new node once it's the sole `brainiac` backend
  (today's setup has never needed to isolate this variable, since brainiac always shared a queue
  with plan/code).
